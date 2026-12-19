package dev.weft.run;

import dev.weft.run.ApprovalDecisionStore.Decision;
import dev.weft.run.RunViews.ApprovalDecisionView;
import dev.weft.run.RunViews.AttemptDetail;
import dev.weft.run.RunViews.EventDetail;
import dev.weft.run.RunViews.LlmUsageView;
import dev.weft.run.RunViews.RunDetail;
import dev.weft.run.RunViews.StepDetail;
import dev.weft.workflow.ApprovalConfig;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Assembles API views from row data. Read-only: every duration here is computed with the
 * injected CLOCK for display; scheduling and deadlines use the database clock.
 */
public class RunViewFactory {

    private final Clock clock;

    public RunViewFactory(Clock clock) {
        this.clock = clock;
    }

    public RunDetail detail(RunRow run, List<StepRow> steps, List<AttemptRow> attempts, List<EventRow> events,
                            List<Decision> decisions) {
        Map<UUID, List<AttemptDetail>> attemptsByStep = new LinkedHashMap<>();
        for (AttemptRow attempt : attempts) {
            Instant end = attempt.finishedAt() == null ? clock.instant() : attempt.finishedAt();
            Long duration = attempt.startedAt() == null ? null
                    : Math.max(0L, Duration.between(attempt.startedAt(), end).toMillis());
            attemptsByStep.computeIfAbsent(attempt.stepRunId(), key -> new ArrayList<>())
                    .add(new AttemptDetail(attempt.attempt(), attempt.status(), attempt.error(),
                            attempt.startedAt(), attempt.finishedAt(), duration));
        }

        Map<UUID, List<ApprovalDecisionView>> decisionsByStep = new LinkedHashMap<>();
        for (Decision decision : decisions) {
            decisionsByStep.computeIfAbsent(decision.stepRunId(), key -> new ArrayList<>())
                    .add(new ApprovalDecisionView(decision.subject(), decision.roles(), decision.decision(),
                            decision.comment(), decision.decidedAt()));
        }

        List<StepDetail> stepDetails = new ArrayList<>();
        for (StepRow step : steps) {
            StepDefinition definition = step.stepIndex() < run.definition().steps().size()
                    ? run.definition().steps().get(step.stepIndex())
                    : null;
            String name = definition == null ? step.stepKey() : definition.label();
            LlmUsageView llm = (step.llmModel() != null || step.llmPromptTokens() != null)
                    ? new LlmUsageView(step.llmModel(), step.llmPromptTokens(), step.llmCompletionTokens(),
                    step.llmCostMicros())
                    : null;
            Integer approvalsRequired = null;
            List<String> approverRoles = null;
            Boolean separationOfDuties = null;
            Integer approvalTimeoutSeconds = null;
            if (definition != null && definition.type() == StepType.APPROVAL) {
                ApprovalConfig policy = definition.approval();
                approvalsRequired = policy == null ? 1 : policy.effectiveRequiredApprovals();
                approverRoles = policy == null ? List.of() : policy.approverRolesOrEmpty();
                separationOfDuties = policy != null && policy.separationOfDutiesEnabled();
                approvalTimeoutSeconds = policy == null ? 3600 : policy.timeoutOrDefault();
            }
            stepDetails.add(new StepDetail(
                    step.id(), step.stepKey(), name, step.stepIndex(), step.type(), step.status(),
                    step.attempt(), step.maxAttempts(), step.scheduledAt(), step.startedAt(), step.finishedAt(),
                    step.durationMs(), step.output(), step.error(), step.approvalPrompt(), step.approvalExpiresAt(),
                    step.approvedBy(), step.decidedAt(), approvalsRequired, approverRoles, separationOfDuties,
                    approvalTimeoutSeconds, llm,
                    decisionsByStep.getOrDefault(step.id(), List.of()),
                    attemptsByStep.getOrDefault(step.id(), List.of())));
        }

        List<EventDetail> eventDetails = events.stream()
                .map(event -> new EventDetail(event.seq(), event.type(), event.payload(), event.createdAt()))
                .toList();

        Instant effectiveEnd = run.finishedAt() == null ? clock.instant() : run.finishedAt();
        Long durationMs = run.startedAt() == null ? null
                : Math.max(0L, Duration.between(run.startedAt(), effectiveEnd).toMillis());

        return new RunDetail(
                run.id(), run.workflowName(), run.workflowVersion(), run.status(), run.createdBy(), run.input(),
                run.error(), run.createdAt(), run.startedAt(), run.finishedAt(), durationMs, stepDetails,
                eventDetails);
    }
}
