package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.weft.api.ApiException;
import dev.weft.auth.Principal;
import dev.weft.engine.StepLifecycleService;
import dev.weft.engine.StepResult;
import dev.weft.run.ApprovalService;
import dev.weft.run.ApprovalService.DecisionRequest;
import dev.weft.run.AttemptStore;
import dev.weft.run.CreateRunRequest;
import dev.weft.run.RunService;
import dev.weft.run.RunService.CreateResult;
import dev.weft.run.RunStatus;
import dev.weft.run.RunViews.ApprovalDecisionView;
import dev.weft.run.RunViews.EventDetail;
import dev.weft.run.RunViews.RunDetail;
import dev.weft.run.RunViews.StepDetail;
import dev.weft.run.StepRow;
import dev.weft.run.StepStatus;
import dev.weft.support.AbstractEngineIT;
import dev.weft.workflow.LlmConfig;
import dev.weft.workflow.RetryPolicy;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import dev.weft.workflow.WorkflowDefinition;
import dev.weft.workflow.WorkflowService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Deterministic tests of the durable engine. No background worker runs here:
 * each test claims and completes steps explicitly, simulates crashes by expiring
 * leases, and asserts on the resulting database state and audit log.
 */
class EngineIT extends AbstractEngineIT {

    @Autowired
    RunService runs;
    @Autowired
    StepLifecycleService lifecycle;
    @Autowired
    ApprovalService approvals;
    @Autowired
    WorkflowService workflows;
    @Autowired
    MeterRegistry meterRegistry;

    private UUID create(String workflow, Map<String, Object> input) {
        // Record a requester so demo workflows with separationOfDuties enabled can be approved.
        return runs.create(new CreateRunRequest(workflow, input), null, "requester").run().id();
    }

    private static Map<String, Object> refundInput(int amount, String message) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", "ORD-1042");
        input.put("customerName", "Aarav Sharma");
        input.put("amount", amount);
        input.put("message", message);
        return input;
    }

    private StepRow claim(String worker) {
        return lifecycle.claim(worker).orElseThrow(() -> new AssertionError("expected a claimable step"));
    }

    private static StepResult triage(String risk) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("intent", "refund");
        output.put("decision", "approve");
        output.put("risk", risk);
        output.put("reason", "Standard refund request within policy");
        return StepResult.of(output, 3);
    }

    private static StepResult lookup() {
        return StepResult.of(Map.of("orderId", "ORD-1042", "item", "Noise-cancelling headphones",
                "eligibleForRefund", true), 8);
    }

    private StepDetail step(RunDetail detail, String key) {
        return detail.steps().stream().filter(s -> s.key().equals(key)).findFirst().orElseThrow();
    }

    private List<String> eventTypes(RunDetail detail) {
        return detail.events().stream().map(EventDetail::type).toList();
    }

    private UUID parkAtApproval(String worker) {
        UUID runId = create("refund-triage", refundInput(1499, "The headphones crackle."));
        lifecycle.complete(claim(worker), worker, triage("low"));
        lifecycle.complete(claim(worker), worker, lookup());
        StepRow approval = claim(worker);
        assertThat(approval.stepKey()).isEqualTo("approval");
        lifecycle.parkForApproval(approval, worker, "Approve a refund of INR 1499 for ORD-1042?", 3600);
        return runId;
    }

    @Test
    void lowAmountRunSkipsApprovalAndCompletesWithAnOrderedAuditLog() {
        UUID runId = create("refund-triage", refundInput(199, "Bought by mistake, please refund."));

        StepRow triage = claim("w1");
        assertThat(triage.stepKey()).isEqualTo("triage");
        assertThat(triage.attempt()).isEqualTo(1);
        assertThat(lifecycle.complete(triage, "w1", triage("low"))).isTrue();

        StepRow lookup = claim("w1");
        assertThat(lookup.stepKey()).isEqualTo("lookup_order");
        assertThat(lifecycle.complete(lookup, "w1", lookup())).isTrue();

        // amount 199 <= 250 and risk low, so the approval step is recorded as SKIPPED
        // in the same transaction that queued issue_refund.
        StepRow refund = claim("w1");
        assertThat(refund.stepKey()).isEqualTo("issue_refund");
        assertThat(lifecycle.complete(refund, "w1", StepResult.of(Map.of("refundId", "RF-TEST", "status", "issued"), 15))).isTrue();

        StepRow reply = claim("w1");
        assertThat(reply.stepKey()).isEqualTo("reply");
        assertThat(lifecycle.complete(reply, "w1", StepResult.of("Hi Aarav, your refund is on its way.", 4))).isTrue();

        assertThat(lifecycle.claim("w1")).isEmpty();

        RunDetail detail = runs.get(runId);
        assertThat(detail.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(detail.error()).isNull();
        assertThat(detail.finishedAt()).isNotNull();
        assertThat(detail.steps()).extracting(StepDetail::key, StepDetail::status).containsExactly(
                org.assertj.core.groups.Tuple.tuple("triage", StepStatus.SUCCEEDED),
                org.assertj.core.groups.Tuple.tuple("lookup_order", StepStatus.SUCCEEDED),
                org.assertj.core.groups.Tuple.tuple("approval", StepStatus.SKIPPED),
                org.assertj.core.groups.Tuple.tuple("issue_refund", StepStatus.SUCCEEDED),
                org.assertj.core.groups.Tuple.tuple("reply", StepStatus.SUCCEEDED));

        StepDetail skipped = step(detail, "approval");
        assertThat(skipped.attempt()).isZero();
        assertThat(skipped.output()).isNull();

        assertThat(eventTypes(detail)).contains("run.created", "step.skipped", "run.succeeded");
        assertThat(detail.events()).extracting(EventDetail::seq)
                .isSorted()
                .startsWith(1)
                .doesNotHaveDuplicates();
    }

    @Test
    void highAmountRunParksDurablyAndResumesAfterApproval() {
        UUID runId = parkAtApproval("w1");

        RunDetail waiting = runs.get(runId);
        assertThat(waiting.status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        StepDetail approval = step(waiting, "approval");
        assertThat(approval.status()).isEqualTo(StepStatus.WAITING_APPROVAL);
        assertThat(approval.approvalPrompt()).contains("INR 1499").contains("ORD-1042");
        assertThat(approval.approvalExpiresAt()).isNotNull();
        assertThat(approval.attempts()).extracting("status").containsExactly(AttemptStore.WAITING);
        // A parked run holds no lease and cannot be claimed by any worker.
        assertThat(jdbc.sql("SELECT lease_owner FROM step_runs WHERE id = ?").param(approval.id()).query(String.class).optional()).isEmpty();
        assertThat(lifecycle.claim("w2")).isEmpty();
        assertThat(waiting.steps()).extracting(StepDetail::key).doesNotContain("issue_refund");

        // The demo refund-triage approval policy (from the workflow DSL) needs two distinct
        // approvers holding REVIEWER or FINANCE; the run creator (requester) cannot approve.
        approvals.decide(runId, approval.id(), new Principal("alice", Set.of("REVIEWER")),
                new DecisionRequest("approve", null, "First check"));
        RunDetail partially = runs.get(runId);
        assertThat(partially.status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        StepDetail firstVote = step(partially, "approval");
        assertThat(firstVote.status()).isEqualTo(StepStatus.WAITING_APPROVAL);
        assertThat(firstVote.approvedBy()).isNull();
        assertThat(firstVote.output()).isNull();
        assertThat(firstVote.attempts()).extracting("status").containsExactly(AttemptStore.WAITING);
        assertThat(firstVote.approvalDecisions()).extracting(ApprovalDecisionView::subject,
                ApprovalDecisionView::decision).containsExactly(org.assertj.core.groups.Tuple.tuple("alice", "approve"));
        assertThat(eventTypes(partially)).contains("approval.requested", "approval.vote_recorded")
                .doesNotContain("approval.approved");
        assertThat(lifecycle.claim("w2")).isEmpty();

        approvals.decide(runId, approval.id(), new Principal("bob", Set.of("FINANCE")),
                new DecisionRequest("approve", null, "Within policy"));

        RunDetail resumed = runs.get(runId);
        assertThat(resumed.status()).isEqualTo(RunStatus.RUNNING);
        StepDetail decided = step(resumed, "approval");
        assertThat(decided.status()).isEqualTo(StepStatus.SUCCEEDED);
        assertThat(decided.approvedBy()).isEqualTo("bob");
        assertThat(decided.decidedAt()).isNotNull();
        Map<?, ?> decidedOutput = (Map<?, ?>) decided.output();
        assertThat(decidedOutput.get("approved")).isEqualTo(true);
        assertThat(decidedOutput.get("decidedBy")).isEqualTo("bob");
        assertThat(decidedOutput.get("comment")).isEqualTo("Within policy");
        assertThat(decidedOutput.get("requiredApprovals")).isEqualTo(2);
        assertThat(decidedOutput.get("approvers")).isEqualTo(List.of("alice", "bob"));
        assertThat(decided.attempts()).extracting("status").containsExactly(AttemptStore.APPROVED);
        assertThat(decided.approvalDecisions()).hasSize(2);
        assertThat(resumed.steps()).extracting(StepDetail::key).contains("issue_refund");
        assertThat(step(resumed, "issue_refund").status()).isEqualTo(StepStatus.QUEUED);
        assertThat(eventTypes(resumed)).contains("approval.requested", "approval.vote_recorded",
                "approval.approved", "step.queued");

        StepRow next = claim("w2");
        assertThat(next.stepKey()).isEqualTo("issue_refund");
        assertThat(lifecycle.complete(next, "w2", StepResult.of(Map.of("refundId", "RF-1", "status", "issued"), 10))).isTrue();
        StepRow reply = claim("w2");
        assertThat(reply.stepKey()).isEqualTo("reply");
        assertThat(lifecycle.complete(reply, "w2", StepResult.of("Done.", 2))).isTrue();
        assertThat(runs.get(runId).status()).isEqualTo(RunStatus.SUCCEEDED);

        // A third decision on the already-decided step is a conflict, not another resume.
        assertThatThrownBy(() -> approvals.decide(runId, approval.id(), new Principal("carol", Set.of("REVIEWER")),
                new DecisionRequest("approve", null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("APPROVAL_NOT_PENDING"));
    }

    @Test
    void rejectionFailsTheRunAndQueuesNothingFurther() {
        UUID runId = parkAtApproval("w1");
        UUID approvalStepId = step(runs.get(runId), "approval").id();

        approvals.decide(runId, approvalStepId, new Principal("bob", Set.of("REVIEWER")),
                new DecisionRequest("reject", null, "Looks like fraud"));

        RunDetail detail = runs.get(runId);
        assertThat(detail.status()).isEqualTo(RunStatus.FAILED);
        assertThat(detail.error()).contains("Approval rejected by bob").contains("Looks like fraud");
        assertThat(step(detail, "approval").status()).isEqualTo(StepStatus.FAILED);
        assertThat(step(detail, "approval").attempts()).extracting("status").containsExactly(AttemptStore.REJECTED);
        assertThat(detail.steps()).extracting(StepDetail::key).doesNotContain("issue_refund", "reply");
        assertThat(eventTypes(detail)).contains("approval.rejected", "run.failed");
        assertThat(lifecycle.claim("w2")).isEmpty();
    }

    @Test
    void invalidDecisionsAndNonApprovalStepsAreRejected() {
        UUID runId = parkAtApproval("w1");
        UUID approvalStepId = step(runs.get(runId), "approval").id();
        UUID triageStepId = step(runs.get(runId), "triage").id();

        Principal reviewer = new Principal("bob", Set.of("REVIEWER"));
        assertThatThrownBy(() -> approvals.decide(runId, approvalStepId, reviewer,
                new DecisionRequest("maybe", null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("INVALID_DECISION"));
        assertThatThrownBy(() -> approvals.decide(runId, triageStepId, reviewer,
                new DecisionRequest("approve", null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("NOT_AN_APPROVAL_STEP"));
        assertThatThrownBy(() -> approvals.decide(UUID.randomUUID(), approvalStepId, reviewer,
                new DecisionRequest("approve", null, null)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("STEP_NOT_FOUND"));
        assertThat(runs.get(runId).status()).isEqualTo(RunStatus.WAITING_APPROVAL);
    }

    @Test
    void expiredLeaseIsRequeuedAndStaleWorkerCannotCommitOrFailTheStep() {
        UUID runId = create("refund-triage", refundInput(199, "Please refund."));
        StepRow first = claim("worker-a");
        assertThat(first.attempt()).isEqualTo(1);

        // Simulate worker-a freezing: its lease expires without a heartbeat.
        jdbc.sql("UPDATE step_runs SET lease_expires_at = now() - interval '1 second' WHERE id = ?")
                .param(first.id()).update();

        assertThat(lifecycle.recoverExpiredLeases()).isGreaterThanOrEqualTo(1);

        RunDetail afterRecovery = runs.get(runId);
        assertThat(afterRecovery.status()).isEqualTo(RunStatus.RUNNING);
        StepDetail recovered = step(afterRecovery, "triage");
        assertThat(recovered.status()).isEqualTo(StepStatus.QUEUED);
        assertThat(recovered.attempts()).extracting("status").containsExactly(AttemptStore.LEASE_EXPIRED);
        assertThat(eventTypes(afterRecovery)).contains("step.lease_expired", "step.retry_scheduled");
        assertThat(afterRecovery.events()).filteredOn(e -> e.type().equals("step.retry_scheduled"))
                .anySatisfy(e -> assertThat(e.payload()).containsEntry("reason", "lease_expired"));

        // worker-b takes over attempt 2 with a fresh fencing token.
        StepRow second = claim("worker-b");
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.attempt()).isEqualTo(2);
        assertThat(second.leaseOwner()).isEqualTo("worker-b");

        // worker-a wakes up late with a success and with a failure: both must be discarded.
        assertThat(lifecycle.complete(first, "worker-a", triage("high"))).isFalse();
        lifecycle.fail(first, "worker-a", "late failure", true, 5, 1.0);

        StepDetail stillOwnedByB = step(runs.get(runId), "triage");
        assertThat(stillOwnedByB.status()).isEqualTo(StepStatus.RUNNING);
        assertThat(stillOwnedByB.attempts()).extracting("status").containsExactly(AttemptStore.LEASE_EXPIRED, AttemptStore.RUNNING);
        assertThat(stillOwnedByB.output()).isNull();

        // worker-b's committed result wins.
        assertThat(lifecycle.complete(second, "worker-b", triage("low"))).isTrue();
        StepDetail committed = step(runs.get(runId), "triage");
        assertThat(committed.status()).isEqualTo(StepStatus.SUCCEEDED);
        assertThat(((Map<?, ?>) committed.output()).get("risk")).isEqualTo("low");
        assertThat(committed.attempts()).extracting("status").containsExactly(AttemptStore.LEASE_EXPIRED, AttemptStore.SUCCEEDED);

        assertThat(meterRegistry.find("weft.steps.stale_completions").counter()).isNotNull();
        assertThat(meterRegistry.find("weft.steps.stale_completions").counter().count()).isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void leaseExpiryOnTheFinalAttemptFailsTheRun() {
        workflows.register(new WorkflowDefinition("single-shot", "one attempt only", List.of(
                new StepDefinition("call", "Call once", StepType.HTTP, null, new RetryPolicy(1, 0L, 1.0, 0L), null,
                        new dev.weft.workflow.HttpConfig("GET", "http://localhost:1/never", null, null, 2), null))));
        UUID runId = create("single-shot", Map.of("x", 1));

        StepRow claimed = claim("worker-a");
        jdbc.sql("UPDATE step_runs SET lease_expires_at = now() - interval '1 second' WHERE id = ?")
                .param(claimed.id()).update();
        lifecycle.recoverExpiredLeases();

        RunDetail detail = runs.get(runId);
        assertThat(detail.status()).isEqualTo(RunStatus.FAILED);
        assertThat(detail.error()).contains("Worker lease expired after 1 attempt");
        assertThat(step(detail, "call").status()).isEqualTo(StepStatus.FAILED);
        assertThat(step(detail, "call").attempts()).extracting("status").containsExactly(AttemptStore.LEASE_EXPIRED);
        assertThat(eventTypes(detail)).contains("run.failed");
    }

    @Test
    void unreviewedApprovalExpiresAndFailsTheRun() {
        workflows.register(new WorkflowDefinition("approval-only", "just a gate", List.of(
                new StepDefinition("gate", "Gate", StepType.APPROVAL, null, null, null, null,
                        new dev.weft.workflow.ApprovalConfig("Ship release {{ run.id }}?", 60)))));
        UUID runId = create("approval-only", Map.of());
        StepRow gate = claim("w1");
        assertThat(gate.stepKey()).isEqualTo("gate");
        lifecycle.parkForApproval(gate, "w1", "Ship release?", 60);
        assertThat(runs.get(runId).status()).isEqualTo(RunStatus.WAITING_APPROVAL);

        jdbc.sql("UPDATE step_runs SET approval_expires_at = now() - interval '5 seconds' WHERE id = ?")
                .param(gate.id()).update();
        assertThat(lifecycle.expireApprovals()).isGreaterThanOrEqualTo(1);

        RunDetail detail = runs.get(runId);
        assertThat(detail.status()).isEqualTo(RunStatus.FAILED);
        assertThat(detail.error()).contains("Approval timed out");
        StepDetail expired = step(detail, "gate");
        assertThat(expired.status()).isEqualTo(StepStatus.FAILED);
        assertThat(expired.attempts()).extracting("status").containsExactly(AttemptStore.EXPIRED);
        assertThat(eventTypes(detail)).contains("approval.expired", "run.failed");

        // Too late to approve.
        UUID stepId = expired.id();
        assertThatThrownBy(() -> approvals.decide(runId, stepId, new DecisionRequest("approve", "alice", null)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("APPROVAL_NOT_PENDING"));
    }

    @Test
    void retryableFailureSchedulesBackoffAndNonRetryableFailureFailsImmediately() {
        workflows.register(new WorkflowDefinition("flaky", "retry semantics", List.of(
                new StepDefinition("call", "Call", StepType.HTTP, null, new RetryPolicy(3, 5_000L, 2.0, 20_000L), null,
                        new dev.weft.workflow.HttpConfig("GET", "http://localhost:1/flaky", null, null, 2), null))));
        UUID runId = create("flaky", Map.of());

        StepRow attempt1 = claim("w1");
        lifecycle.fail(attempt1, "w1", "HTTP 503 from GET /flaky", true, 12, 1.0);

        RunDetail retrying = runs.get(runId);
        assertThat(retrying.status()).isEqualTo(RunStatus.RUNNING);
        StepDetail waiting = step(retrying, "call");
        assertThat(waiting.status()).isEqualTo(StepStatus.RETRY_SCHEDULED);
        assertThat(waiting.error()).contains("503");
        assertThat(waiting.attempts()).extracting("status").containsExactly(AttemptStore.FAILED);

        // Backoff of 5s means the step is not claimable yet.
        assertThat(lifecycle.claim("w2")).isEmpty();
        assertThat(retrying.events()).filteredOn(e -> e.type().equals("step.retry_scheduled"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.payload()).containsEntry("nextAttempt", 2);
                    assertThat(((Number) e.payload().get("delayMs")).longValue()).isBetween(4_000L, 6_000L);
                });

        // Move the clock forward on this row only.
        jdbc.sql("UPDATE step_runs SET scheduled_at = now() - interval '1 second' WHERE id = ?")
                .param(attempt1.id()).update();
        StepRow attempt2 = claim("w2");
        assertThat(attempt2.attempt()).isEqualTo(2);

        // A 4xx-style error is classified as non-retryable: the run fails at once.
        lifecycle.fail(attempt2, "w2", "HTTP 400 invalid request", false, 9, 1.0);

        RunDetail failed = runs.get(runId);
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(failed.error()).contains("Step 'call' failed").contains("HTTP 400");
        assertThat(step(failed, "call").status()).isEqualTo(StepStatus.FAILED);
        assertThat(step(failed, "call").attempts()).extracting("status").containsExactly(AttemptStore.FAILED, AttemptStore.FAILED);
        assertThat(eventTypes(failed)).contains("step.failed", "run.failed");
        assertThat(lifecycle.claim("w3")).isEmpty();
    }

    @Test
    void runKeepsTheWorkflowDefinitionItStartedWith() {
        StepDefinition firstV1 = new StepDefinition("first", "First", StepType.LLM, null, null,
                new LlmConfig(null, null, "prompt v1", 0.0, 50, false), null, null);
        workflows.register(new WorkflowDefinition("snap-flow", "v1", List.of(firstV1)));
        UUID oldRun = create("snap-flow", Map.of("name", "old"));

        StepDefinition firstV2 = new StepDefinition("first", "First", StepType.LLM, null, null,
                new LlmConfig(null, null, "prompt v2", 0.0, 50, false), null, null);
        StepDefinition secondV2 = new StepDefinition("second", "Second", StepType.LLM, null, null,
                new LlmConfig(null, null, "extra step", 0.0, 50, false), null, null);
        workflows.register(new WorkflowDefinition("snap-flow", "v2", List.of(firstV2, secondV2)));
        assertThat(workflows.get("snap-flow").version()).isEqualTo(2);

        StepRow oldStep = claim("w1");
        assertThat(oldStep.runId()).isEqualTo(oldRun);
        assertThat(oldStep.stepKey()).isEqualTo("first");
        assertThat(lifecycle.complete(oldStep, "w1", StepResult.of("done", 1))).isTrue();

        RunDetail oldDetail = runs.get(oldRun);
        assertThat(oldDetail.workflowVersion()).isEqualTo(1);
        assertThat(oldDetail.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(oldDetail.steps()).hasSize(1);

        UUID newRun = create("snap-flow", Map.of("name", "new"));
        StepRow newFirst = claim("w1");
        assertThat(newFirst.runId()).isEqualTo(newRun);
        assertThat(lifecycle.complete(newFirst, "w1", StepResult.of("done", 1))).isTrue();
        StepRow newSecond = claim("w1");
        assertThat(newSecond.runId()).isEqualTo(newRun);
        assertThat(newSecond.stepKey()).isEqualTo("second");
        assertThat(lifecycle.complete(newSecond, "w1", StepResult.of("done", 1))).isTrue();

        RunDetail newDetail = runs.get(newRun);
        assertThat(newDetail.workflowVersion()).isEqualTo(2);
        assertThat(newDetail.steps()).extracting(StepDetail::key).containsExactly("first", "second");
        assertThat(newDetail.status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void idempotencyKeyReplaysTheSameRunAndRejectsDifferentPayloads() {
        CreateRunRequest request = new CreateRunRequest("refund-triage", refundInput(199, "Please refund."));
        CreateResult first = runs.create(request, "order-2087-once");
        assertThat(first.replayed()).isFalse();

        CreateResult replay = runs.create(request, "order-2087-once");
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.run().id()).isEqualTo(first.run().id());
        assertThat(countRuns()).isEqualTo(1);
        assertThat(eventTypes(replay.run())).filteredOn("run.created"::equals).hasSize(1);

        CreateRunRequest different = new CreateRunRequest("refund-triage", refundInput(999, "Different amount."));
        assertThatThrownBy(() -> runs.create(different, "order-2087-once"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("IDEMPOTENCY_KEY_REUSED"));
        assertThat(countRuns()).isEqualTo(1);
    }

    @Test
    void concurrentSubmissionsWithTheSameIdempotencyKeyConvergeOnOneRun() throws Exception {
        CreateRunRequest request = new CreateRunRequest("refund-triage", refundInput(199, "Concurrent submit."));
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<CreateResult> task = () -> {
                start.await();
                return runs.create(request, "concurrent-key");
            };
            List<Future<CreateResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(task));
            }
            start.countDown();
            List<CreateResult> results = new ArrayList<>();
            for (Future<CreateResult> future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }

            assertThat(results).extracting(r -> r.run().id()).containsOnly(results.get(0).run().id());
            assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
            assertThat(countRuns()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private long countRuns() {
        return jdbc.sql("SELECT count(*) FROM runs").query(Long.class).single();
    }
}
