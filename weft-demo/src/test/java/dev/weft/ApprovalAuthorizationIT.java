package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.weft.api.ApiException;
import dev.weft.auth.Principal;
import dev.weft.engine.StepLifecycleService;
import dev.weft.run.ApprovalService;
import dev.weft.run.ApprovalService.DecisionRequest;
import dev.weft.run.AttemptStore;
import dev.weft.run.CreateRunRequest;
import dev.weft.run.RunService;
import dev.weft.run.RunStatus;
import dev.weft.run.RunViews.ApprovalDecisionView;
import dev.weft.run.RunViews.EventDetail;
import dev.weft.run.RunViews.RunDetail;
import dev.weft.run.RunViews.StepDetail;
import dev.weft.run.StepRow;
import dev.weft.run.StepStatus;
import dev.weft.support.AbstractEngineIT;
import dev.weft.workflow.ApprovalConfig;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import dev.weft.workflow.WorkflowDefinition;
import dev.weft.workflow.WorkflowService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Approval authorization semantics driven directly through the services: role
 * eligibility, separation of duties, quorum, idempotent replay/conflict, veto and
 * expiry — with the worker disabled and steps claimed explicitly, like EngineIT.
 */
class ApprovalAuthorizationIT extends AbstractEngineIT {

    @Autowired
    RunService runs;
    @Autowired
    StepLifecycleService lifecycle;
    @Autowired
    ApprovalService approvals;
    @Autowired
    WorkflowService workflows;

    private record Parked(UUID runId, UUID stepId) {
    }

    private Parked registerAndPark(String name, ApprovalConfig policy, String createdBy) {
        workflows.register(new WorkflowDefinition(name, "approval authorization test", List.of(
                new StepDefinition("gate", "Gate", StepType.APPROVAL, null, null, null, null, policy))));
        UUID runId = runs.create(new CreateRunRequest(name, Map.of("amount", 1000)),
                "approval-auth-" + name + "-" + UUID.randomUUID(), createdBy).run().id();
        StepRow gate = lifecycle.claim("worker-a").orElseThrow();
        assertThat(gate.stepKey()).isEqualTo("gate");
        lifecycle.parkForApproval(gate, "worker-a", "Approve request?", 60);
        return new Parked(runId, gate.id());
    }

    private static Principal principal(String subject, String... roles) {
        return Principal.of(subject, roles);
    }

    private static StepDetail step(RunDetail detail, String key) {
        return detail.steps().stream().filter(s -> s.key().equals(key)).findFirst().orElseThrow();
    }

    private static void assertApiError(Throwable thrown, int status, String code, String messageFragment) {
        assertThat(thrown).isInstanceOf(ApiException.class);
        ApiException api = (ApiException) thrown;
        assertThat(api.status()).isEqualTo(status);
        assertThat(api.code()).isEqualTo(code);
        assertThat(api.getMessage()).contains(messageFragment);
    }

    @Test
    void roleRestrictedApprovalRejectsIneligiblePrincipalsAndAcceptsEligibleOnes() {
        Parked parked = registerAndPark("role-gated", new ApprovalConfig(
                "Approve refund?", 60, List.of("REVIEWER", "FINANCE"), 1, false), "requester");

        // Wrong role: denied, state untouched, no decision recorded.
        assertThatThrownBy(() -> approvals.decide(parked.runId(), parked.stepId(),
                principal("intern", "INTERN"), new DecisionRequest("approve", null, "ok")))
                .satisfies(e -> assertApiError(e, 403, "ROLE_REQUIRED", "REVIEWER"));
        RunDetail afterDenial = runs.get(parked.runId());
        assertThat(afterDenial.status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        assertThat(step(afterDenial, "gate").approvalDecisions()).isEmpty();

        // The legacy overload has no roles and fails closed on a role-restricted step.
        assertThatThrownBy(() -> approvals.decide(parked.runId(), parked.stepId(),
                new DecisionRequest("approve", "alice", "legacy call")))
                .satisfies(e -> assertApiError(e, 403, "ROLE_REQUIRED", "roles [FINANCE, REVIEWER]"));

        // An eligible role (compared case-insensitively, ROLE_ prefix ignored) finalizes it.
        approvals.decide(parked.runId(), parked.stepId(), principal("alice", "ROLE_reviewer"),
                new DecisionRequest("approve", null, "Within policy"));
        RunDetail done = runs.get(parked.runId());
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail gate = step(done, "gate");
        assertThat(gate.status()).isEqualTo(StepStatus.SUCCEEDED);
        assertThat(gate.approvedBy()).isEqualTo("alice");
        assertThat(gate.attempts()).extracting("status").containsExactly(AttemptStore.APPROVED);
        assertThat(gate.approvalDecisions()).extracting(ApprovalDecisionView::subject,
                ApprovalDecisionView::decision, ApprovalDecisionView::comment)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("alice", "approve", "Within policy"));
        assertThat(gate.approvalDecisions().get(0).roles()).containsExactly("REVIEWER");

        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) gate.output();
        assertThat(output).containsEntry("approved", true).containsEntry("decidedBy", "alice")
                .containsEntry("comment", "Within policy").containsEntry("requiredApprovals", 1)
                .containsEntry("approvers", List.of("alice"));
        assertThat(done.events()).extracting(EventDetail::type).contains("approval.approved");
    }

    @Test
    void separationOfDutiesBlocksTheRequesterAndUnverifiableRuns() {
        Parked parked = registerAndPark("sod-flow", new ApprovalConfig(
                "Approve expense?", 60, List.of("MANAGER"), 1, true), "manager-1");

        // Requester holds the right role but cannot approve their own run.
        assertThatThrownBy(() -> approvals.decide(parked.runId(), parked.stepId(),
                principal("manager-1", "MANAGER"), new DecisionRequest("approve", null, null)))
                .satisfies(e -> assertApiError(e, 403, "SELF_APPROVAL_FORBIDDEN", "manager-1"));
        assertThat(runs.get(parked.runId()).status()).isEqualTo(RunStatus.WAITING_APPROVAL);

        // A different eligible manager can approve.
        approvals.decide(parked.runId(), parked.stepId(), principal("manager-2", "MANAGER"),
                new DecisionRequest("approve", null, null));
        assertThat(runs.get(parked.runId()).status()).isEqualTo(RunStatus.SUCCEEDED);

        // A run with no recorded requester cannot satisfy separation of duties (fail closed).
        Parked noCreator = registerAndPark("sod-unverifiable", new ApprovalConfig(
                "Approve expense?", 60, List.of("MANAGER"), 1, true), null);
        assertThatThrownBy(() -> approvals.decide(noCreator.runId(), noCreator.stepId(),
                principal("manager-2", "MANAGER"), new DecisionRequest("approve", null, null)))
                .satisfies(e -> assertApiError(e, 403, "SOD_UNVERIFIABLE", "no recorded requester"));
        assertThat(runs.get(noCreator.runId()).status()).isEqualTo(RunStatus.WAITING_APPROVAL);
    }

    @Test
    void quorumWaitsForDistinctApproversAndTreatsDuplicateVotesIdempotently() {
        Parked parked = registerAndPark("quorum-flow", new ApprovalConfig(
                "Two approvals needed?", 60, List.of("REVIEWER", "FINANCE"), 2, false), "requester");

        // First approval: recorded, run stays parked.
        approvals.decide(parked.runId(), parked.stepId(), principal("alice", "REVIEWER"),
                new DecisionRequest("approve", null, "First check"));
        RunDetail one = runs.get(parked.runId());
        assertThat(one.status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        StepDetail gateOne = step(one, "gate");
        assertThat(gateOne.status()).isEqualTo(StepStatus.WAITING_APPROVAL);
        assertThat(gateOne.approvedBy()).isNull();
        assertThat(gateOne.output()).isNull();
        assertThat(gateOne.attempts()).extracting("status").containsExactly(AttemptStore.WAITING);
        assertThat(gateOne.approvalDecisions()).extracting(ApprovalDecisionView::subject)
                .containsExactly("alice");
        assertThat(one.events()).filteredOn(e -> e.type().equals("approval.vote_recorded"))
                .singleElement()
                .satisfies(e -> assertThat(e.payload())
                        .containsEntry("approvedBy", "alice")
                        .containsEntry("approvals", 1)
                        .containsEntry("requiredApprovals", 2));
        long eventsAfterFirst = one.events().size();

        // Same decision again is an idempotent no-op: no new row, no new event.
        approvals.decide(parked.runId(), parked.stepId(), principal("alice", "REVIEWER"),
                new DecisionRequest("approve", null, "First check"));
        RunDetail repeat = runs.get(parked.runId());
        assertThat(repeat.events()).hasSize((int) eventsAfterFirst);
        assertThat(step(repeat, "gate").approvalDecisions()).hasSize(1);
        assertThat(repeat.status()).isEqualTo(RunStatus.WAITING_APPROVAL);

        // Same principal changing its mind is a conflict.
        assertThatThrownBy(() -> approvals.decide(parked.runId(), parked.stepId(),
                principal("alice", "REVIEWER"), new DecisionRequest("reject", null, "Changed mind")))
                .satisfies(e -> assertApiError(e, 409, "ALREADY_DECIDED", "alice"));

        // Second distinct eligible principal completes the quorum.
        approvals.decide(parked.runId(), parked.stepId(), principal("bob", "FINANCE"),
                new DecisionRequest("approve", null, "Second check"));
        RunDetail done = runs.get(parked.runId());
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail gate = step(done, "gate");
        assertThat(gate.status()).isEqualTo(StepStatus.SUCCEEDED);
        assertThat(gate.approvedBy()).isEqualTo("bob");
        assertThat(gate.attempts()).extracting("status").containsExactly(AttemptStore.APPROVED);
        assertThat(gate.approvalDecisions()).extracting(ApprovalDecisionView::subject,
                        ApprovalDecisionView::decision, ApprovalDecisionView::comment)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("alice", "approve", "First check"),
                        org.assertj.core.groups.Tuple.tuple("bob", "approve", "Second check"));

        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) gate.output();
        assertThat(output).containsEntry("approved", true).containsEntry("decidedBy", "bob")
                .containsEntry("comment", "Second check").containsEntry("requiredApprovals", 2)
                .containsEntry("approvers", List.of("alice", "bob"));
        assertThat(done.events()).extracting(EventDetail::type)
                .contains("approval.vote_recorded", "approval.approved");
    }

    @Test
    void anyEligiblePrincipalCanVetoWhileAQuorumIsPending() {
        Parked parked = registerAndPark("quorum-veto", new ApprovalConfig(
                "Two approvals needed?", 60, List.of("REVIEWER", "FINANCE"), 2, false), "requester");

        approvals.decide(parked.runId(), parked.stepId(), principal("alice", "REVIEWER"),
                new DecisionRequest("approve", null, "Looks fine"));
        approvals.decide(parked.runId(), parked.stepId(), principal("bob", "FINANCE"),
                new DecisionRequest("reject", null, "Budget freeze"));

        RunDetail failed = runs.get(parked.runId());
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(failed.error()).contains("Approval rejected by bob").contains("Budget freeze");
        StepDetail gate = step(failed, "gate");
        assertThat(gate.status()).isEqualTo(StepStatus.FAILED);
        assertThat(gate.approvedBy()).isEqualTo("bob");
        assertThat(gate.attempts()).extracting("status").containsExactly(AttemptStore.REJECTED);
        assertThat(gate.approvalDecisions()).extracting(ApprovalDecisionView::subject,
                        ApprovalDecisionView::decision)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("alice", "approve"),
                        org.assertj.core.groups.Tuple.tuple("bob", "reject"));
        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) gate.output();
        assertThat(output).containsEntry("approved", false).containsEntry("approvers", List.of("alice"));
        assertThat(failed.events()).extracting(EventDetail::type)
                .contains("approval.rejected", "run.failed")
                .doesNotContain("approval.approved", "run.succeeded");
    }

    @Test
    void partialQuorumExpiresAtTheDeadlineAndKeepsItsVotes() {
        Parked parked = registerAndPark("quorum-expiry", new ApprovalConfig(
                "Two approvals needed?", 60, List.of("REVIEWER"), 2, false), "requester");
        approvals.decide(parked.runId(), parked.stepId(), principal("alice", "REVIEWER"),
                new DecisionRequest("approve", null, "First"));

        jdbc.sql("UPDATE step_runs SET approval_expires_at = now() - interval '5 seconds' WHERE id = ?")
                .param(parked.stepId()).update();
        assertThat(lifecycle.expireApprovals()).isGreaterThanOrEqualTo(1);

        RunDetail expired = runs.get(parked.runId());
        assertThat(expired.status()).isEqualTo(RunStatus.FAILED);
        assertThat(expired.error()).contains("Approval timed out");
        assertThat(step(expired, "gate").approvalDecisions()).hasSize(1);
        assertThat(expired.events()).extracting(EventDetail::type)
                .contains("approval.expired", "run.failed");

        // Once expired, even a second eligible approval is rejected as no longer pending.
        assertThatThrownBy(() -> approvals.decide(parked.runId(), parked.stepId(),
                principal("bob", "REVIEWER"), new DecisionRequest("approve", null, "Too late")))
                .satisfies(e -> assertApiError(e, 409, "APPROVAL_NOT_PENDING", "not waiting for approval"));
    }
}
