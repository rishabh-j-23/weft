package dev.weft.run;

import static dev.weft.engine.Advancer.payload;

import dev.weft.api.ApiException;
import dev.weft.engine.Advancer;
import dev.weft.engine.StepLifecycleService;
import dev.weft.engine.WeftMetrics;
import dev.weft.workflow.StepType;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    private final StepStore steps;
    private final RunStore runs;
    private final AttemptStore attempts;
    private final EventStore events;
    private final RunViewFactory views;
    private final Advancer advancer;
    private final WeftMetrics metrics;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ApprovalService(StepStore steps, RunStore runs, AttemptStore attempts, EventStore events,
                           RunViewFactory views, Advancer advancer, WeftMetrics metrics, TransactionTemplate tx,
                           Clock clock) {
        this.steps = steps;
        this.runs = runs;
        this.attempts = attempts;
        this.events = events;
        this.views = views;
        this.advancer = advancer;
        this.metrics = metrics;
        this.tx = tx;
        this.clock = clock;
    }

    public record DecisionRequest(String decision, String decidedBy, String comment) {
    }

    /**
     * Durably records a human decision. Approval is a normal state transition in the
     * same database as everything else, so it works even if the worker that parked
     * the run is long gone.
     */
    public void decide(UUID runId, UUID stepId, DecisionRequest request) {
        String decision = request == null || request.decision() == null
                ? ""
                : request.decision().trim().toLowerCase(Locale.ROOT);
        if (!decision.equals("approve") && !decision.equals("reject")) {
            throw ApiException.badRequest("INVALID_DECISION", "decision must be 'approve' or 'reject'");
        }
        String decidedBy = request.decidedBy() == null || request.decidedBy().isBlank()
                ? "reviewer"
                : request.decidedBy().trim();
        if (decidedBy.length() > 80) {
            throw ApiException.badRequest("INVALID_DECISION", "decidedBy must be at most 80 characters");
        }
        String comment = request.comment() == null ? "" : request.comment().trim();
        if (comment.length() > 500) {
            throw ApiException.badRequest("INVALID_DECISION", "comment must be at most 500 characters");
        }

        MDC.put("runId", runId.toString());
        try {
            tx.executeWithoutResult(status -> {
                StepRow step = steps.findByIdForUpdate(stepId)
                        .filter(candidate -> candidate.runId().equals(runId))
                        .orElseThrow(() -> ApiException.notFound("STEP_NOT_FOUND",
                                "No step " + stepId + " in run " + runId));
                if (step.type() != StepType.APPROVAL) {
                    throw ApiException.conflict("NOT_AN_APPROVAL_STEP", "Step '" + step.stepKey() + "' is not an approval step");
                }
                if (step.status() != StepStatus.WAITING_APPROVAL) {
                    throw ApiException.conflict("APPROVAL_NOT_PENDING",
                            "Step '" + step.stepKey() + "' is not waiting for approval (status " + step.status() + ")");
                }
                RunRow run = runs.findByIdForUpdate(runId)
                        .orElseThrow(() -> ApiException.notFound("RUN_NOT_FOUND", "No run with id " + runId));
                if (run.status() != RunStatus.WAITING_APPROVAL) {
                    throw ApiException.conflict("RUN_NOT_WAITING",
                            "Run is not waiting for approval (status " + run.status() + ")");
                }

                long waitedMs = step.startedAt() == null ? 0L
                        : Math.max(0L, Duration.between(step.startedAt(), clock.instant()).toMillis());
                boolean approved = decision.equals("approve");
                Map<String, Object> output = new LinkedHashMap<>();
                output.put("approved", approved);
                output.put("decidedBy", decidedBy);
                if (!comment.isEmpty()) {
                    output.put("comment", comment);
                }
                output.put("decidedAt", clock.instant().toString());

                if (approved) {
                    attempts.finishOpen(step.id(), step.attempt(), AttemptStore.APPROVED, null);
                    steps.approve(step.id(), output, decidedBy, waitedMs);
                    events.append(runId, "approval.approved", payload(
                            "step", step.stepKey(),
                            "approvedBy", decidedBy,
                            "comment", comment,
                            "waitedMs", waitedMs));
                    metrics.approvalDecided("approved", waitedMs);

                    Map<String, Object> context = StepLifecycleService.withStepOutput(run.context(), step.stepKey(), output);
                    advancer.startNextStep(run, step.stepIndex() + 1, context);
                    log.info("Run {} step {} approved by {} after {} ms", runId, step.stepKey(), decidedBy, waitedMs);
                } else {
                    String error = "Approval rejected by " + decidedBy + (comment.isEmpty() ? "" : ": " + comment);
                    attempts.finishOpen(step.id(), step.attempt(), AttemptStore.REJECTED, error);
                    steps.reject(step.id(), output, decidedBy, waitedMs, error);
                    runs.markFailed(runId, "Step '" + step.stepKey() + "' failed: " + error);
                    events.append(runId, "approval.rejected", payload(
                            "step", step.stepKey(),
                            "approvedBy", decidedBy,
                            "comment", comment,
                            "waitedMs", waitedMs));
                    events.append(runId, "run.failed", payload("step", step.stepKey(), "error", error));
                    metrics.approvalDecided("rejected", waitedMs);
                    metrics.runFinished(run.workflowName(), RunStatus.FAILED);
                    log.info("Run {} step {} rejected by {}", runId, step.stepKey(), decidedBy);
                }
            });
        } finally {
            MDC.remove("runId");
        }
    }
}
