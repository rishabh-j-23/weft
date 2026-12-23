package dev.weft.run;

import dev.weft.agent.AgentState;
import dev.weft.agent.AgentStateStore;
import dev.weft.agent.AgentToolCall;
import dev.weft.agent.AgentToolCallStore;
import dev.weft.agent.AgentToolDecision;
import dev.weft.agent.AgentToolDecisionStore;
import dev.weft.run.ApprovalDecisionStore.Decision;
import dev.weft.run.RunViews.AgentToolCallView;
import dev.weft.run.RunViews.AgentToolDecisionView;
import dev.weft.run.RunViews.AgentView;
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
    private final AgentStateStore agentStates;
    private final AgentToolCallStore agentToolCalls;
    private final AgentToolDecisionStore agentToolDecisions;

    /**
     * Backwards-compatible constructor without agent views; {@code AGENT} steps then
     * render with a null {@code agent} field.
     */
    public RunViewFactory(Clock clock) {
        this(clock, null, null, null);
    }

    public RunViewFactory(Clock clock, AgentStateStore agentStates, AgentToolCallStore agentToolCalls,
                          AgentToolDecisionStore agentToolDecisions) {
        this.clock = clock;
        this.agentStates = agentStates;
        this.agentToolCalls = agentToolCalls;
        this.agentToolDecisions = agentToolDecisions;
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
            AgentView agent = step.type() == StepType.AGENT ? agentView(step.id()) : null;
            Integer approvalsRequired = null;
            List<String> approverRoles = null;
            Boolean separationOfDuties = null;
            Integer approvalTimeoutSeconds = null;
            ApprovalConfig approvalPolicy = null;
            if (definition != null && definition.type() == StepType.APPROVAL) {
                approvalPolicy = definition.approval();
            } else if (definition != null && definition.type() == StepType.AGENT && agent != null
                    && agent.pendingToolCallId() != null && definition.agent() != null) {
                // A parked agent step exposes the policy of its pending tool-call approval
                // through the same fields the dashboard/API use for step-level approvals.
                for (AgentToolCallView call : agent.toolCalls()) {
                    if (agent.pendingToolCallId().equals(call.toolCallId())) {
                        approvalPolicy = definition.agent().approvalFor(call.tool());
                        break;
                    }
                }
            }
            if (approvalPolicy != null) {
                approvalsRequired = approvalPolicy.effectiveRequiredApprovals();
                approverRoles = approvalPolicy.approverRolesOrEmpty();
                separationOfDuties = approvalPolicy.separationOfDutiesEnabled();
                approvalTimeoutSeconds = approvalPolicy.timeoutOrDefault();
            } else if (definition != null && definition.type() == StepType.APPROVAL) {
                // Legacy approval step without a policy block: defaults.
                approvalsRequired = 1;
                approverRoles = List.of();
                separationOfDuties = false;
                approvalTimeoutSeconds = 3600;
            }
            stepDetails.add(new StepDetail(
                    step.id(), step.stepKey(), name, step.stepIndex(), step.type(), step.status(),
                    step.attempt(), step.maxAttempts(), step.scheduledAt(), step.startedAt(), step.finishedAt(),
                    step.durationMs(), step.output(), step.error(), step.approvalPrompt(), step.approvalExpiresAt(),
                    step.approvedBy(), step.decidedAt(), approvalsRequired, approverRoles, separationOfDuties,
                    approvalTimeoutSeconds, llm,
                    decisionsByStep.getOrDefault(step.id(), List.of()),
                    attemptsByStep.getOrDefault(step.id(), List.of()),
                    agent));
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

    private AgentView agentView(UUID stepRunId) {
        if (agentStates == null || agentToolCalls == null) {
            return null;
        }
        AgentState state = agentStates.find(stepRunId).orElse(null);
        if (state == null) {
            return null;
        }
        Map<String, List<AgentToolDecisionView>> decisionsByCall = new LinkedHashMap<>();
        if (agentToolDecisions != null) {
            for (AgentToolDecision decision : agentToolDecisions.findByStepId(stepRunId)) {
                decisionsByCall.computeIfAbsent(decision.toolCallId(), key -> new ArrayList<>())
                        .add(new AgentToolDecisionView(decision.subject(), decision.roles(), decision.decision(),
                                decision.comment(), decision.decidedAt()));
            }
        }
        List<AgentToolCallView> toolCalls = new ArrayList<>();
        for (AgentToolCall call : agentToolCalls.findByStepId(stepRunId)) {
            toolCalls.add(new AgentToolCallView(
                    call.toolCallId(), call.sequence(), call.idempotencyKey(), call.toolName(), call.arguments(),
                    call.status(), call.result(), call.error(), call.approvalPrompt(), call.approvalExpiresAt(),
                    call.approvedBy(), call.decidedAt(), call.startedAt(), call.finishedAt(), call.durationMs(),
                    decisionsByCall.getOrDefault(call.toolCallId(), List.of())));
        }
        return new AgentView(
                state.status(), state.model(), state.turnCount(), state.toolCallCount(), state.promptTokens(),
                state.completionTokens(), state.costMicros(), state.pendingToolCallId(), state.stopReason(),
                state.finalOutput(), state.transcript(), toolCalls);
    }
}
