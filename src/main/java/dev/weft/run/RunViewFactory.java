package dev.weft.run;

import dev.weft.run.RunViews.AttemptDetail;
import dev.weft.run.RunViews.EventDetail;
import dev.weft.run.RunViews.LlmUsageView;
import dev.weft.run.RunViews.RunDetail;
import dev.weft.run.RunViews.StepDetail;
import dev.weft.workflow.StepDefinition;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class RunViewFactory {

    private final Clock clock;

    public RunViewFactory(Clock clock) {
        this.clock = clock;
    }

    public RunDetail detail(RunRow run, List<StepRow> steps, List<AttemptRow> attempts, List<EventRow> events) {
        Map<UUID, List<AttemptDetail>> attemptsByStep = new LinkedHashMap<>();
        for (AttemptRow attempt : attempts) {
            Instant end = attempt.finishedAt() == null ? clock.instant() : attempt.finishedAt();
            Long duration = attempt.startedAt() == null ? null
                    : Math.max(0L, Duration.between(attempt.startedAt(), end).toMillis());
            attemptsByStep.computeIfAbsent(attempt.stepRunId(), key -> new ArrayList<>())
                    .add(new AttemptDetail(attempt.attempt(), attempt.status(), attempt.error(),
                            attempt.startedAt(), attempt.finishedAt(), duration));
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
            stepDetails.add(new StepDetail(
                    step.id(), step.stepKey(), name, step.stepIndex(), step.type(), step.status(),
                    step.attempt(), step.maxAttempts(), step.scheduledAt(), step.startedAt(), step.finishedAt(),
                    step.durationMs(), step.output(), step.error(), step.approvalPrompt(), step.approvalExpiresAt(),
                    step.approvedBy(), step.decidedAt(), llm,
                    attemptsByStep.getOrDefault(step.id(), List.of())));
        }

        List<EventDetail> eventDetails = events.stream()
                .map(event -> new EventDetail(event.seq(), event.type(), event.payload(), event.createdAt()))
                .toList();

        Instant effectiveEnd = run.finishedAt() == null ? clock.instant() : run.finishedAt();
        Long durationMs = run.startedAt() == null ? null
                : Math.max(0L, Duration.between(run.startedAt(), effectiveEnd).toMillis());

        return new RunDetail(
                run.id(), run.workflowName(), run.workflowVersion(), run.status(), run.input(), run.error(),
                run.createdAt(), run.startedAt(), run.finishedAt(), durationMs, stepDetails, eventDetails);
    }
}
