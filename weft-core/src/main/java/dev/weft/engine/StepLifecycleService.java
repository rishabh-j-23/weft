package dev.weft.engine;

import static dev.weft.engine.Advancer.payload;

import dev.weft.agent.AgentState;
import dev.weft.agent.AgentStateStore;
import dev.weft.agent.AgentToolCall;
import dev.weft.agent.AgentToolCallStore;
import dev.weft.config.WeftProperties;
import dev.weft.run.AttemptStore;
import dev.weft.run.EventStore;
import dev.weft.run.RunRow;
import dev.weft.run.RunStatus;
import dev.weft.run.RunStore;
import dev.weft.run.StepRow;
import dev.weft.run.StepStore;
import dev.weft.workflow.RetryPolicy;
import dev.weft.workflow.StepDefinition;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Owns every durable state transition around a step. Each method is one database
 * transaction, with explicit row locks and fencing checks: a worker may only commit
 * a result if it still owns the current attempt's lease.
 */
public class StepLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(StepLifecycleService.class);

    private final RunStore runs;
    private final StepStore steps;
    private final AttemptStore attempts;
    private final EventStore events;
    private final Advancer advancer;
    private final WeftMetrics metrics;
    private final TransactionTemplate tx;
    private final WeftProperties properties;
    private final Clock clock;
    private final AgentToolCallStore agentToolCalls;
    private final AgentStateStore agentStates;

    /**
     * Backwards-compatible constructor for callers without agent stores. Expired agent
     * tool-call approvals then fall back to the classic fail-the-run behaviour.
     */
    public StepLifecycleService(RunStore runs, StepStore steps, AttemptStore attempts, EventStore events,
                                Advancer advancer, WeftMetrics metrics, TransactionTemplate tx,
                                WeftProperties properties, Clock clock) {
        this(runs, steps, attempts, events, advancer, metrics, tx, properties, clock, null, null);
    }

    public StepLifecycleService(RunStore runs, StepStore steps, AttemptStore attempts, EventStore events,
                                Advancer advancer, WeftMetrics metrics, TransactionTemplate tx,
                                WeftProperties properties, Clock clock, AgentToolCallStore agentToolCalls,
                                AgentStateStore agentStates) {
        this.runs = runs;
        this.steps = steps;
        this.attempts = attempts;
        this.events = events;
        this.advancer = advancer;
        this.metrics = metrics;
        this.tx = tx;
        this.properties = properties;
        this.clock = clock;
        this.agentToolCalls = agentToolCalls;
        this.agentStates = agentStates;
    }

    /**
     * Claims a runnable step and opens its attempt in one transaction. The attempt
     * number is the fencing token used by every later write from that worker.
     */
    public Optional<StepRow> claim(String workerId) {
        return tx.execute(status -> steps.claimNext(workerId, properties.worker().leaseDurationMs())
                .map(step -> {
                    attempts.insertRunning(step.id(), step.attempt());
                    return step;
                }));
    }

    public boolean complete(StepRow claimed, String workerId, StepResult result) {
        Boolean committed = tx.execute(status -> {
            StepRow step = steps.findByIdForUpdate(claimed.id()).orElse(null);
            if (!owns(step, workerId, claimed.attempt())) {
                metrics.staleCompletion();
                log.warn("Discarding stale success for step {} attempt {} from {}", claimed.id(), claimed.attempt(), workerId);
                return false;
            }
            RunRow run = runs.findByIdForUpdate(step.runId()).orElse(null);
            if (run == null || run.status() != RunStatus.RUNNING) {
                metrics.staleCompletion();
                log.warn("Run {} is no longer RUNNING; discarding result for step {}", step.runId(), step.stepKey());
                return false;
            }

            attempts.finishOpen(step.id(), step.attempt(), AttemptStore.SUCCEEDED, null);
            steps.markSucceeded(step.id(), result.output(), result.durationMs(), result.llmModel(),
                    result.promptTokens(), result.completionTokens(), result.costMicros());
            metrics.attempt(step.type(), "succeeded");
            metrics.stepDuration(step.type(), "SUCCEEDED", result.durationMs());
            if (result.llmModel() != null) {
                metrics.llmUsage(result.llmModel(),
                        result.promptTokens() == null ? 0 : result.promptTokens(),
                        result.completionTokens() == null ? 0 : result.completionTokens(),
                        result.costMicros() == null ? 0L : result.costMicros());
            }
            events.append(run.id(), "step.succeeded", payload(
                    "step", step.stepKey(),
                    "index", step.stepIndex(),
                    "attempt", step.attempt(),
                    "durationMs", result.durationMs()));

            Map<String, Object> context = withStepOutput(run.context(), step.stepKey(), result.output());
            advancer.startNextStep(run, step.stepIndex() + 1, context);
            log.debug("Step {}/{} succeeded for run {} in {} ms", step.stepIndex(), step.stepKey(), run.id(), result.durationMs());
            return true;
        });
        return Boolean.TRUE.equals(committed);
    }

    public void fail(StepRow claimed, String workerId, String error, boolean retryable, long durationMs, double jitter) {
        tx.executeWithoutResult(status -> {
            StepRow step = steps.findByIdForUpdate(claimed.id()).orElse(null);
            if (!owns(step, workerId, claimed.attempt())) {
                metrics.staleCompletion();
                log.warn("Discarding stale failure for step {} attempt {} from {}", claimed.id(), claimed.attempt(), workerId);
                return;
            }
            RunRow run = runs.findByIdForUpdate(step.runId()).orElseThrow();

            attempts.finishOpen(step.id(), step.attempt(), AttemptStore.FAILED, error);
            metrics.attempt(step.type(), "failed");
            metrics.stepDuration(step.type(), "FAILED", durationMs);
            events.append(run.id(), "step.attempt_failed", payload(
                    "step", step.stepKey(),
                    "index", step.stepIndex(),
                    "attempt", step.attempt(),
                    "durationMs", durationMs,
                    "error", error,
                    "willRetry", retryable && step.attempt() < step.maxAttempts()));

            if (retryable && step.attempt() < step.maxAttempts()) {
                RetryPolicy policy = definitionOf(run, step).effectiveRetry();
                long delayMs = policy.delayForFailure(step.attempt(), jitter);
                steps.scheduleRetry(step.id(), delayMs, error);
                events.append(run.id(), "step.retry_scheduled", payload(
                        "step", step.stepKey(),
                        "attempt", step.attempt(),
                        "nextAttempt", step.attempt() + 1,
                        "delayMs", delayMs,
                        "reason", "error",
                        "error", error));
                metrics.retry(step.type(), "error");
                log.info("Run {} step {} attempt {}/{} failed, retrying in {} ms: {}",
                        run.id(), step.stepKey(), step.attempt(), step.maxAttempts(), delayMs, error);
                return;
            }

            String terminal = "Step '" + step.stepKey() + "' failed: " + error;
            steps.markFailed(step.id(), error, durationMs);
            runs.markFailed(run.id(), terminal);
            events.append(run.id(), "step.failed", payload(
                    "step", step.stepKey(),
                    "attempt", step.attempt(),
                    "error", error));
            events.append(run.id(), "run.failed", payload("step", step.stepKey(), "error", error));
            metrics.runFinished(run.workflowName(), RunStatus.FAILED);
            log.info("Run {} failed at step {} after {} attempt(s): {}", run.id(), step.stepKey(), step.attempt(), error);
        });
    }

    public void parkForApproval(StepRow claimed, String workerId, String prompt, int timeoutSeconds) {
        tx.executeWithoutResult(status -> {
            StepRow step = steps.findByIdForUpdate(claimed.id()).orElse(null);
            if (!owns(step, workerId, claimed.attempt())) {
                metrics.staleCompletion();
                return;
            }
            RunRow run = runs.findByIdForUpdate(step.runId()).orElseThrow();
            if (run.status() != RunStatus.RUNNING) {
                return;
            }
            steps.parkForApproval(step.id(), prompt, timeoutSeconds);
            attempts.markWaiting(step.id(), step.attempt());
            runs.markWaitingApproval(run.id());
            events.append(run.id(), "approval.requested", payload(
                    "step", step.stepKey(),
                    "index", step.stepIndex(),
                    "prompt", prompt,
                    "timeoutSeconds", timeoutSeconds));
            metrics.approvalRequested();
            log.info("Run {} is waiting for approval on step {}", run.id(), step.stepKey());
        });
    }

    /**
     * Requeues (or terminally fails) steps whose worker stopped heartbeating.
     */
    public int recoverExpiredLeases() {
        Integer recovered = tx.execute(status -> {
            var expired = steps.findExpiredLeases(50);
            for (StepRow step : expired) {
                steps.findByIdForUpdate(step.id());
                RunRow run = runs.findByIdForUpdate(step.runId()).orElse(null);
                if (run == null) {
                    continue;
                }
                attempts.finishOpen(step.id(), step.attempt(), AttemptStore.LEASE_EXPIRED, "Worker lease expired");
                metrics.attempt(step.type(), "lease_expired");
                events.append(run.id(), "step.lease_expired", payload(
                        "step", step.stepKey(),
                        "attempt", step.attempt(),
                        "worker", step.leaseOwner()));

                if (step.attempt() < step.maxAttempts()) {
                    steps.requeueAfterLeaseExpiry(step.id(), "Previous worker lease expired");
                    events.append(run.id(), "step.retry_scheduled", payload(
                            "step", step.stepKey(),
                            "attempt", step.attempt(),
                            "nextAttempt", step.attempt() + 1,
                            "delayMs", 0,
                            "reason", "lease_expired"));
                    metrics.retry(step.type(), "lease_expired");
                    log.warn("Recovered expired lease on run {} step {} attempt {}/{} (previous worker {})",
                            run.id(), step.stepKey(), step.attempt(), step.maxAttempts(), step.leaseOwner());
                } else {
                    String error = "Worker lease expired after " + step.attempt() + " attempt(s)";
                    long durationMs = elapsed(step.startedAt());
                    steps.markFailed(step.id(), error, durationMs);
                    runs.markFailed(run.id(), "Step '" + step.stepKey() + "' failed: " + error);
                    events.append(run.id(), "step.failed", payload(
                            "step", step.stepKey(),
                            "attempt", step.attempt(),
                            "error", error));
                    events.append(run.id(), "run.failed", payload("step", step.stepKey(), "error", error));
                    metrics.runFinished(run.workflowName(), RunStatus.FAILED);
                    log.error("Run {} failed at step {} after lease expired on final attempt", run.id(), step.stepKey());
                }
            }
            return expired.size();
        });
        return recovered == null ? 0 : recovered;
    }

    /**
     * Fails approvals that were not decided before their deadline.
     */
    public int expireApprovals() {
        Integer expiredCount = tx.execute(status -> {
            var expired = steps.findExpiredApprovals(50);
            for (StepRow step : expired) {
                steps.findByIdForUpdate(step.id());
                RunRow run = runs.findByIdForUpdate(step.runId()).orElse(null);
                if (run == null) {
                    continue;
                }
                if (step.type() == dev.weft.workflow.StepType.AGENT
                        && agentToolCalls != null && agentStates != null) {
                    expireAgentToolApproval(step, run);
                    continue;
                }
                long waitedMs = elapsed(step.startedAt());
                String error = "Approval timed out after " + elapsedSeconds(step.startedAt()) + "s";
                attempts.finishOpen(step.id(), step.attempt(), AttemptStore.EXPIRED, error);
                steps.expireApproval(step.id(), error, waitedMs);
                runs.markFailed(run.id(), "Step '" + step.stepKey() + "' failed: " + error);
                events.append(run.id(), "approval.expired", payload(
                        "step", step.stepKey(),
                        "attempt", step.attempt(),
                        "waitedMs", waitedMs));
                events.append(run.id(), "run.failed", payload("step", step.stepKey(), "error", error));
                metrics.approvalDecided("expired", waitedMs);
                metrics.runFinished(run.workflowName(), RunStatus.FAILED);
                log.info("Run {} approval step {} expired after {} ms", run.id(), step.stepKey(), waitedMs);
            }
            return expired.size();
        });
        return expiredCount == null ? 0 : expiredCount;
    }

    /**
     * Expires a pending agent tool-call approval. Unlike step-level approvals, a timeout
     * does not fail the run: the tool call is marked EXPIRED, the agent step is requeued,
     * and the next worker feeds the timeout back to the model as a tool error so it can
     * finish without the side effect.
     */
    private void expireAgentToolApproval(StepRow step, RunRow run) {
        AgentState state = agentStates.find(step.id()).orElse(null);
        String callId = state == null ? null : state.pendingToolCallId();
        AgentToolCall call = callId == null ? null
                : agentToolCalls.findPendingForUpdate(step.id(), callId).orElse(null);
        long waitedMs = elapsed(step.startedAt());
        if (call == null || !AgentToolCall.AWAITING_APPROVAL.equals(call.status())) {
            // No resolvable pending call: fall back to the classic timeout failure so the
            // run cannot stay parked forever.
            String error = "Approval timed out after " + elapsedSeconds(step.startedAt()) + "s";
            attempts.finishOpen(step.id(), step.attempt(), AttemptStore.EXPIRED, error);
            steps.expireApproval(step.id(), error, waitedMs);
            runs.markFailed(run.id(), "Step '" + step.stepKey() + "' failed: " + error);
            events.append(run.id(), "approval.expired", payload(
                    "step", step.stepKey(), "attempt", step.attempt(), "waitedMs", waitedMs));
            events.append(run.id(), "run.failed", payload("step", step.stepKey(), "error", error));
            metrics.approvalDecided("expired", waitedMs);
            metrics.runFinished(run.workflowName(), RunStatus.FAILED);
            return;
        }
        String error = "Approval for tool call '" + call.toolName() + "' timed out after "
                + elapsedSeconds(step.startedAt()) + "s";
        agentToolCalls.markExpired(step.id(), call.toolCallId(), error);
        agentStates.setRunning(step.id(), call.toolCallId());
        attempts.finishOpen(step.id(), step.attempt(), AttemptStore.EXPIRED, error);
        StepDefinition definition = definitionOf(run, step);
        int nextMaxAttempts = (int) Math.min(Integer.MAX_VALUE,
                (long) step.attempt() + Math.max(2, definition.effectiveRetry().attempts()));
        steps.requeueAfterToolApproval(step.id(), nextMaxAttempts);
        runs.markRunning(run.id(), run.context(), step.stepIndex());
        events.append(run.id(), "agent.tool_call.approval_expired", payload(
                "step", step.stepKey(),
                "index", step.stepIndex(),
                "toolCallId", call.toolCallId(),
                "tool", call.toolName(),
                "idempotencyKey", call.idempotencyKey(),
                "waitedMs", waitedMs,
                "error", error));
        metrics.approvalDecided("expired", waitedMs);
        metrics.agentToolApproval("expired");
        log.info("Run {} agent step {} tool call {}/{} approval expired after {} ms; step requeued",
                run.id(), step.stepKey(), call.toolName(), call.toolCallId(), waitedMs);
    }

    private boolean owns(StepRow step, String workerId, int claimedAttempt) {
        return step != null
                && step.status() == dev.weft.run.StepStatus.RUNNING
                && Objects.equals(step.leaseOwner(), workerId)
                && step.attempt() == claimedAttempt;
    }

    public static Map<String, Object> withStepOutput(Map<String, Object> context, String stepKey, Object output) {
        Map<String, Object> updated = new LinkedHashMap<>(context == null ? Map.of() : context);
        Map<String, Object> stepOutputs = new LinkedHashMap<>();
        Object existing = updated.get("steps");
        if (existing instanceof Map<?, ?> existingMap) {
            existingMap.forEach((key, value) -> stepOutputs.put(String.valueOf(key), value));
        }
        // Stored as { output: ... } so workflow expressions read naturally as
        // steps.<key>.output.<field>.
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("output", output);
        stepOutputs.put(stepKey, entry);
        updated.put("steps", stepOutputs);
        return updated;
    }

    private StepDefinition definitionOf(RunRow run, StepRow step) {
        return run.definition().steps().get(step.stepIndex());
    }

    private long elapsed(Instant since) {
        if (since == null) {
            return 0L;
        }
        return Math.max(0L, Duration.between(since, clock.instant()).toMillis());
    }

    private long elapsedSeconds(Instant since) {
        return Math.max(0L, elapsed(since) / 1000L);
    }
}
