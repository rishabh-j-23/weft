package dev.weft.run;

import static dev.weft.engine.Advancer.payload;

import dev.weft.api.ApiException;
import dev.weft.auth.Principal;
import dev.weft.engine.Advancer;
import dev.weft.engine.StepLifecycleService;
import dev.weft.engine.WeftMetrics;
import dev.weft.run.ApprovalDecisionStore.Decision;
import dev.weft.run.RunViews.RunDetail;
import dev.weft.workflow.ApprovalConfig;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Records human decisions on parked approval steps, enforcing the workflow's approval
 * policy from the run's definition snapshot:
 *
 * <ul>
 *   <li><b>Eligibility:</b> if {@code approverRoles} is non-empty, the principal must hold at
 *       least one listed role (case-insensitive, {@code ROLE_} prefix ignored).</li>
 *   <li><b>Separation of duties:</b> when enabled, the run's {@code createdBy} principal
 *       cannot decide the step; a run without a recorded creator cannot be decided.</li>
 *   <li><b>Quorum:</b> {@code requiredApprovals} distinct approving principals (default 1)
 *       finalize the step; earlier approvals are stored as votes and the run stays
 *       {@code WAITING_APPROVAL}. A rejection by an eligible principal vetoes immediately.</li>
 *   <li><b>Idempotent replay:</b> the same principal repeating the same decision is a no-op;
 *       the same principal trying to change its decision is a {@code 409 ALREADY_DECIDED}.</li>
 * </ul>
 *
 * <p>All checks and the state change happen under the {@code step_runs} row lock and then
 * the {@code runs} row lock, matching the engine's lock order.
 */
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    /**
     * HTTP/legacy decision payload. {@code decidedBy} is honoured only when no
     * authenticated {@link Principal} is available (unsecured starter mode).
     */
    public record DecisionRequest(String decision, String decidedBy, String comment) {
    }

    private final StepStore steps;
    private final RunStore runs;
    private final AttemptStore attempts;
    private final EventStore events;
    private final ApprovalDecisionStore decisions;
    private final RunViewFactory views;
    private final Advancer advancer;
    private final WeftMetrics metrics;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ApprovalService(StepStore steps, RunStore runs, AttemptStore attempts, EventStore events,
                           ApprovalDecisionStore decisions, RunViewFactory views, Advancer advancer,
                           WeftMetrics metrics, TransactionTemplate tx, Clock clock) {
        this.steps = steps;
        this.runs = runs;
        this.attempts = attempts;
        this.events = events;
        this.decisions = decisions;
        this.views = views;
        this.advancer = advancer;
        this.metrics = metrics;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * Legacy entry point for unsecured/direct callers: the request's {@code decidedBy}
     * becomes the principal subject with no roles (defaulting to {@code reviewer}).
     * Role-restricted approvals fail closed with {@code 403 ROLE_REQUIRED} when no
     * authenticated principal is available.
     */
    public void decide(UUID runId, UUID stepId, DecisionRequest request) {
        String decidedBy = request == null || request.decidedBy() == null ? "" : request.decidedBy().trim();
        if (decidedBy.isEmpty()) {
            decidedBy = "reviewer";
        }
        if (decidedBy.length() > 80) {
            throw ApiException.badRequest("INVALID_DECISION", "decidedBy must be at most 80 characters");
        }
        decide(runId, stepId, new Principal(decidedBy, Set.of()), request);
    }

    /**
     * Records {@code principal}'s decision on a parked approval step. The request's
     * {@code decidedBy} field is ignored here: identity comes from the authenticated
     * principal.
     */
    public void decide(UUID runId, UUID stepId, Principal principal, DecisionRequest request) {
        if (principal == null) {
            throw ApiException.badRequest("INVALID_PRINCIPAL", "An authenticated principal is required");
        }
        String decision = request == null || request.decision() == null
                ? ""
                : request.decision().trim().toLowerCase(Locale.ROOT);
        if (!decision.equals("approve") && !decision.equals("reject")) {
            throw ApiException.badRequest("INVALID_DECISION", "decision must be 'approve' or 'reject'");
        }
        String comment = request.comment() == null ? "" : request.comment().trim();
        if (comment.length() > 500) {
            throw ApiException.badRequest("INVALID_DECISION", "comment must be at most 500 characters");
        }
        if (runId == null || stepId == null) {
            throw ApiException.badRequest("INVALID_DECISION", "runId and stepId are required");
        }

        MDC.put("runId", runId.toString());
        try {
            tx.executeWithoutResult(status -> decideInTransaction(runId, stepId, principal, decision, comment));
        } finally {
            MDC.remove("runId");
        }
    }

    private void decideInTransaction(UUID runId, UUID stepId, Principal principal, String decision, String comment) {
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

        StepDefinition definition = run.definition().steps().get(step.stepIndex());
        ApprovalConfig policy = definition.approval();
        authorize(policy, run, step, principal);

        var existing = decisions.findByStepAndSubject(step.id(), principal.subject());
        if (existing.isPresent()) {
            if (existing.get().decision().equals(decision)) {
                log.info("Ignoring duplicate {} decision for run {} step {} by {}",
                        decision, runId, step.stepKey(), principal.subject());
                return;
            }
            throw ApiException.conflict("ALREADY_DECIDED",
                    "Principal '" + principal.subject() + "' already recorded '" + existing.get().decision()
                            + "' for step '" + step.stepKey() + "'");
        }

        decisions.insert(step.id(), principal.subject(), principal.roles(), decision, comment);
        List<Decision> all = decisions.findByStepId(step.id());
        List<String> approvers = all.stream()
                .filter(d -> d.decision().equals("approve"))
                .map(Decision::subject)
                .toList();
        int requiredApprovals = policy == null ? 1 : policy.effectiveRequiredApprovals();
        boolean approved = decision.equals("approve");
        long waitedMs = step.startedAt() == null ? 0L
                : Math.max(0L, Duration.between(step.startedAt(), clock.instant()).toMillis());

        if (approved && approvers.size() < requiredApprovals) {
            events.append(runId, "approval.vote_recorded", payload(
                    "step", step.stepKey(),
                    "index", step.stepIndex(),
                    "approvedBy", principal.subject(),
                    "comment", comment,
                    "approvals", approvers.size(),
                    "requiredApprovals", requiredApprovals,
                    "waitedMs", waitedMs));
            metrics.approvalVote("approve");
            log.info("Run {} step {} recorded approval {}/{} by {}",
                    runId, step.stepKey(), approvers.size(), requiredApprovals, principal.subject());
            return;
        }

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("approved", approved);
        output.put("decidedBy", principal.subject());
        if (!comment.isEmpty()) {
            output.put("comment", comment);
        }
        output.put("decidedAt", clock.instant().toString());
        output.put("requiredApprovals", requiredApprovals);
        output.put("approvers", approvers);

        if (approved) {
            attempts.finishOpen(step.id(), step.attempt(), AttemptStore.APPROVED, null);
            steps.approve(step.id(), output, principal.subject(), waitedMs);
            events.append(runId, "approval.approved", payload(
                    "step", step.stepKey(),
                    "approvedBy", principal.subject(),
                    "comment", comment,
                    "waitedMs", waitedMs,
                    "approvals", approvers,
                    "requiredApprovals", requiredApprovals));
            metrics.approvalDecided("approved", waitedMs);
            metrics.approvalVote("approve");

            Map<String, Object> context = StepLifecycleService.withStepOutput(run.context(), step.stepKey(), output);
            advancer.startNextStep(run, step.stepIndex() + 1, context);
            log.info("Run {} step {} approved by {} after {} ms ({}/{} approvals)",
                    runId, step.stepKey(), principal.subject(), waitedMs, approvers.size(), requiredApprovals);
        } else {
            String error = "Approval rejected by " + principal.subject() + (comment.isEmpty() ? "" : ": " + comment);
            attempts.finishOpen(step.id(), step.attempt(), AttemptStore.REJECTED, error);
            steps.reject(step.id(), output, principal.subject(), waitedMs, error);
            runs.markFailed(runId, "Step '" + step.stepKey() + "' failed: " + error);
            events.append(runId, "approval.rejected", payload(
                    "step", step.stepKey(),
                    "approvedBy", principal.subject(),
                    "comment", comment,
                    "waitedMs", waitedMs,
                    "approvals", approvers,
                    "requiredApprovals", requiredApprovals));
            events.append(runId, "run.failed", payload("step", step.stepKey(), "error", error));
            metrics.approvalDecided("rejected", waitedMs);
            metrics.approvalVote("reject");
            metrics.runFinished(run.workflowName(), RunStatus.FAILED);
            log.info("Run {} step {} rejected by {}", runId, step.stepKey(), principal.subject());
        }
    }

    private void authorize(ApprovalConfig policy, RunRow run, StepRow step, Principal principal) {
        List<String> requiredRoles = policy == null ? List.of() : policy.approverRolesOrEmpty();
        if (!requiredRoles.isEmpty() && !principal.hasAnyRole(requiredRoles)) {
            Set<String> allowed = new TreeSet<>();
            for (String role : requiredRoles) {
                allowed.add(Principal.normaliseRole(role));
            }
            throw ApiException.forbidden("ROLE_REQUIRED",
                    "Principal '" + principal.subject() + "' needs one of roles " + allowed
                            + " to decide step '" + step.stepKey() + "'");
        }
        if (policy != null && policy.separationOfDutiesEnabled()) {
            String createdBy = run.createdBy();
            if (createdBy == null || createdBy.isBlank()) {
                throw ApiException.forbidden("SOD_UNVERIFIABLE",
                        "Run has no recorded requester; separation of duties cannot be verified for step '"
                                + step.stepKey() + "'");
            }
            if (createdBy.trim().equalsIgnoreCase(principal.subject())) {
                throw ApiException.forbidden("SELF_APPROVAL_FORBIDDEN",
                        "Requester '" + principal.subject() + "' cannot decide approval step '" + step.stepKey()
                                + "' (separation of duties)");
            }
        }
    }
}
