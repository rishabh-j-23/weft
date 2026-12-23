package dev.weft.agent;

import static dev.weft.engine.Advancer.payload;

import dev.weft.engine.WeftMetrics;
import dev.weft.run.AttemptStore;
import dev.weft.run.EventStore;
import dev.weft.run.RunRow;
import dev.weft.run.RunStatus;
import dev.weft.run.RunStore;
import dev.weft.run.StepRow;
import dev.weft.run.StepStatus;
import dev.weft.run.StepStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Fenced durable writes for agent steps. Every method locks {@code step_runs} first,
 * verifies the worker still owns the current attempt's lease, and only then touches
 * agent tables / the run row. A stale worker can therefore never append a transcript
 * message, change a tool call, or deliver a tool result.
 *
 * <p>Lock order is always step_runs -> runs (or just step_runs when the run row is not
 * needed), matching the rest of the engine.
 */
public class AgentPersistenceService {

    private static final Logger log = LoggerFactory.getLogger(AgentPersistenceService.class);

    public record Session(AgentState state, List<AgentToolCall> calls) {
    }

    private final TransactionTemplate tx;
    private final StepStore steps;
    private final RunStore runs;
    private final AttemptStore attempts;
    private final EventStore events;
    private final AgentStateStore states;
    private final AgentToolCallStore toolCalls;
    private final WeftMetrics metrics;

    public AgentPersistenceService(TransactionTemplate tx, StepStore steps, RunStore runs, AttemptStore attempts,
                                   EventStore events, AgentStateStore states, AgentToolCallStore toolCalls,
                                   WeftMetrics metrics) {
        this.tx = tx;
        this.steps = steps;
        this.runs = runs;
        this.attempts = attempts;
        this.events = events;
        this.states = states;
        this.toolCalls = toolCalls;
        this.metrics = metrics;
    }

    /**
     * Loads the durable session, creating it on the first worker attempt. Returns empty
     * when this worker has already lost its lease.
     */
    public Optional<Session> bootstrap(StepRow claimed, String workerId, String model, AgentMessage system,
                                       AgentMessage user, int maxTurns, int maxToolCalls) {
        return tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return Optional.<Session>empty();
            }
            Optional<AgentState> existing = states.find(step.id());
            if (existing.isEmpty()) {
                if (step.type() != dev.weft.workflow.StepType.AGENT) {
                    return Optional.<Session>empty();
                }
                List<AgentMessage> transcript = new ArrayList<>();
                if (system != null && !system.content().isBlank()) {
                    transcript.add(system);
                }
                transcript.add(user);
                AgentState fresh = new AgentState(step.id(), AgentState.RUNNING, model, 0, 0, 0, 0, 0L,
                        null, transcript, null, null, null, null);
                states.insert(fresh);
                events.append(step.runId(), "agent.started", payload(
                        "step", step.stepKey(),
                        "index", step.stepIndex(),
                        "attempt", step.attempt(),
                        "maxTurns", maxTurns,
                        "maxToolCalls", maxToolCalls,
                        "model", model));
                AgentState stored = states.find(step.id()).orElseThrow();
                return Optional.of(new Session(stored, List.of()));
            }
            return Optional.of(new Session(existing.get(), toolCalls.findByStepId(step.id())));
        });
    }

    /**
     * Persists one model turn (assistant message, any requested tool calls, and usage)
     * atomically. Tool-call rows are inserted before any tool executes, so their stable
     * idempotency keys are always durable first.
     */
    public boolean recordAssistantTurn(StepRow claimed, String workerId, AgentMessage assistant,
                                       List<ToolCall> requestedCalls, String model, int promptTokens,
                                       int completionTokens, long costMicros) {
        Boolean ok = tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentState state = states.find(step.id()).orElseThrow();
            int nextTurn = state.turnCount() + 1;
            List<AgentMessage> transcript = append(step.id(), state.transcript(), assistant);
            AgentState updated = state.withUsage(model, nextTurn, state.toolCallCount() + requestedCalls.size(),
                    state.promptTokens() + promptTokens, state.completionTokens() + completionTokens,
                    state.costMicros() + costMicros).withMessages(transcript);
            states.update(updated);

            int sequence = toolCalls.nextSequence(step.id());
            List<String> requestedIds = new ArrayList<>();
            for (ToolCall call : requestedCalls) {
                String idempotencyKey = step.runId() + ":" + step.stepKey() + ":" + call.id();
                toolCalls.insert(step.id(), call.id(), sequence, idempotencyKey, call.name(), call.arguments(),
                        AgentToolCall.NEW);
                requestedIds.add(call.id());
                events.append(step.runId(), "agent.tool_call.requested", payload(
                        "step", step.stepKey(),
                        "index", step.stepIndex(),
                        "toolCallId", call.id(),
                        "tool", call.name(),
                        "idempotencyKey", idempotencyKey,
                        "sequence", sequence));
                sequence++;
            }
            events.append(step.runId(), "agent.turn", payload(
                    "step", step.stepKey(),
                    "turn", nextTurn,
                    "toolCalls", requestedIds,
                    "promptTokens", promptTokens,
                    "completionTokens", completionTokens,
                    "costMicros", costMicros,
                    "model", model));
            metrics.agentTurn(requestedCalls.isEmpty() ? "final" : "tools");
            log.debug("Agent step {} recorded turn {} ({} tool call(s))", step.stepKey(), nextTurn, requestedCalls.size());
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    /**
     * Appends a non-model message (for example schema-correction feedback) to the
     * transcript under the lease fence.
     */
    public boolean appendMessages(StepRow claimed, String workerId, List<AgentMessage> messages) {
        Boolean ok = tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentState state = states.find(step.id()).orElseThrow();
            List<AgentMessage> transcript = new ArrayList<>(state.transcript());
            transcript.addAll(messages);
            states.update(state.withMessages(transcript));
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    public boolean recordOutputFeedback(StepRow claimed, String workerId, AgentMessage corrective, String error) {
        Boolean ok = tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentState state = states.find(step.id()).orElseThrow();
            List<AgentMessage> transcript = new ArrayList<>(state.transcript());
            transcript.add(corrective);
            states.update(state.withMessages(transcript));
            events.append(step.runId(), "agent.output_invalid", payload(
                    "step", step.stepKey(),
                    "error", truncate(error, 500)));
            metrics.agentGuardrail("invalid_output");
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    public boolean markToolRunning(StepRow claimed, String workerId, String toolCallId) {
        Boolean ok = tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentToolCall call = toolCalls.findPendingForUpdate(step.id(), toolCallId).orElse(null);
            if (call == null || call.terminal()) {
                return false;
            }
            toolCalls.markRunning(step.id(), toolCallId);
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    /**
     * Parks the whole run for a dynamic tool-call approval. The step becomes
     * WAITING_APPROVAL and releases its lease while the transcript and tool call stay
     * durable in PostgreSQL.
     */
    public boolean parkForToolApproval(StepRow claimed, String workerId, AgentToolCall call, String prompt,
                                       int timeoutSeconds) {
        Boolean ok = tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentToolCall fresh = toolCalls.findPendingForUpdate(step.id(), call.toolCallId()).orElse(null);
            if (fresh == null || fresh.terminal()) {
                return false;
            }
            RunRow run = runs.findByIdForUpdate(step.runId()).orElse(null);
            if (run == null || run.status() != RunStatus.RUNNING) {
                return false;
            }
            AgentState state = states.find(step.id()).orElseThrow();
            states.update(state.withStatus(AgentState.WAITING_TOOL_APPROVAL)
                    .withPendingToolCallId(call.toolCallId()));
            toolCalls.markAwaitingApproval(step.id(), call.toolCallId(), prompt, timeoutSeconds);
            steps.parkForApproval(step.id(), prompt, timeoutSeconds);
            attempts.markWaiting(step.id(), step.attempt());
            runs.markWaitingApproval(run.id());
            events.append(step.runId(), "agent.tool_call.approval_requested", payload(
                    "step", step.stepKey(),
                    "index", step.stepIndex(),
                    "toolCallId", call.toolCallId(),
                    "tool", call.toolName(),
                    "idempotencyKey", call.idempotencyKey(),
                    "prompt", prompt,
                    "timeoutSeconds", timeoutSeconds));
            metrics.approvalRequested();
            metrics.agentToolApproval("requested");
            log.info("Run {} agent step {} parked for approval of tool call {}/{}",
                    step.runId(), step.stepKey(), call.toolName(), call.toolCallId());
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    /**
     * Persists the outcome of an executed tool call and appends the tool message to
     * the transcript in the same fenced transaction.
     */
    public boolean finishToolCall(StepRow claimed, String workerId, AgentToolCall call, String outcome,
                                  Object result, String error, long durationMs, AgentMessage toolMessage) {
        Boolean ok = tx.execute(txStatus -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentState state = states.find(step.id()).orElseThrow();
            // If this is a replay of a call that already finished in an earlier attempt
            // (crash between tool execution and transcript append cannot happen, but a
            // lease expiry just after commit can), do not duplicate the tool message.
            boolean alreadyDelivered = hasToolMessage(state.transcript(), call.toolCallId());
            if (!alreadyDelivered) {
                toolCalls.finish(step.id(), call.toolCallId(), outcome, result, error, durationMs);
            }
            List<AgentMessage> transcript = alreadyDelivered
                    ? state.transcript() : append(step.id(), state.transcript(), toolMessage);
            AgentState updated = state.withMessages(transcript);
            if (Objects.equals(updated.pendingToolCallId(), call.toolCallId())) {
                updated = updated.withPendingToolCallId(null);
            }
            states.update(updated);
            boolean success = AgentToolCall.SUCCEEDED.equals(outcome);
            events.append(step.runId(), success ? "agent.tool_call.completed" : "agent.tool_call.failed", payload(
                    "step", step.stepKey(),
                    "index", step.stepIndex(),
                    "toolCallId", call.toolCallId(),
                    "tool", call.toolName(),
                    "idempotencyKey", call.idempotencyKey(),
                    "status", outcome,
                    "durationMs", durationMs,
                    "error", error == null ? null : truncate(error, 500)));
            if (!success) {
                // The error is returned to the model as the tool message committed above.
                events.append(step.runId(), "agent.tool_call.failed_fed_back", payload(
                        "step", step.stepKey(),
                        "index", step.stepIndex(),
                        "toolCallId", call.toolCallId(),
                        "tool", call.toolName(),
                        "idempotencyKey", call.idempotencyKey(),
                        "status", outcome));
            }
            metrics.agentToolCall(call.toolName(), success ? "succeeded" : "failed", durationMs);
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    /**
     * Appends a tool result for a call whose terminal state was set outside the worker
     * loop (for example a denied approval decided by a human).
     */
    public boolean appendToolResult(StepRow claimed, String workerId, AgentToolCall call, AgentMessage toolMessage) {
        Boolean ok = tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentState state = states.find(step.id()).orElseThrow();
            if (hasToolMessage(state.transcript(), call.toolCallId())) {
                return true;
            }
            List<AgentMessage> transcript = append(step.id(), state.transcript(), toolMessage);
            AgentState updated = state.withMessages(transcript);
            if (Objects.equals(updated.pendingToolCallId(), call.toolCallId())) {
                updated = updated.withPendingToolCallId(null);
            }
            states.update(updated);
            String eventType = switch (call.status() == null ? "" : call.status()) {
                case AgentToolCall.DENIED -> "agent.tool_call.denied_fed_back";
                case AgentToolCall.EXPIRED -> "agent.tool_call.expired_fed_back";
                case AgentToolCall.FAILED -> "agent.tool_call.failed_fed_back";
                default -> "agent.tool_call.result_fed_back";
            };
            events.append(step.runId(), eventType, payload(
                    "step", step.stepKey(),
                    "index", step.stepIndex(),
                    "toolCallId", call.toolCallId(),
                    "tool", call.toolName(),
                    "idempotencyKey", call.idempotencyKey(),
                    "status", call.status()));
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    public boolean complete(StepRow claimed, String workerId, Object finalOutput, String stopReason) {
        Boolean ok = tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentState state = states.find(step.id()).orElseThrow();
            states.update(state.completed(finalOutput, stopReason));
            events.append(step.runId(), "agent.completed", payload(
                    "step", step.stepKey(),
                    "index", step.stepIndex(),
                    "stopReason", stopReason,
                    "turns", state.turnCount(),
                    "toolCalls", state.toolCallCount(),
                    "promptTokens", state.promptTokens(),
                    "completionTokens", state.completionTokens(),
                    "costMicros", state.costMicros()));
            metrics.agentCompleted(stopReason, state.turnCount(), state.toolCallCount());
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    /**
     * Records a fatal guardrail trigger and marks the durable agent state FAILED so a
     * crash between the event and step failure cannot accidentally resume and succeed.
     */
    public boolean recordGuardrail(StepRow claimed, String workerId, String reason, String message,
                                   Map<String, Object> extra) {
        Boolean ok = tx.execute(status -> {
            StepRow step = lockOwned(claimed, workerId);
            if (step == null) {
                return false;
            }
            AgentState state = states.find(step.id()).orElseThrow();
            states.update(state.failed(reason));
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("step", step.stepKey());
            data.put("index", step.stepIndex());
            data.put("reason", reason);
            data.put("message", truncate(message, 600));
            if (extra != null) {
                data.putAll(extra);
            }
            String specific = guardrailEventType(reason);
            events.append(step.runId(), specific, data);
            if (!"agent.guardrail.triggered".equals(specific)) {
                events.append(step.runId(), "agent.guardrail.triggered", data);
            }
            metrics.agentGuardrail(reason);
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    public AgentState state(UUID stepRunId) {
        return states.find(stepRunId).orElse(null);
    }

    public List<AgentToolCall> calls(UUID stepRunId) {
        return toolCalls.findByStepId(stepRunId);
    }

    private StepRow lockOwned(StepRow claimed, String workerId) {
        StepRow step = steps.findByIdForUpdate(claimed.id()).orElse(null);
        if (!owns(step, workerId, claimed.attempt())) {
            metrics.staleCompletion();
            log.warn("Discarding stale agent write for step {} attempt {} from {}", claimed.id(), claimed.attempt(), workerId);
            return null;
        }
        return step;
    }

    private static boolean owns(StepRow step, String workerId, int claimedAttempt) {
        return step != null
                && step.status() == StepStatus.RUNNING
                && Objects.equals(step.leaseOwner(), workerId)
                && step.attempt() == claimedAttempt;
    }

    private static List<AgentMessage> append(UUID stepRunId, List<AgentMessage> current, AgentMessage message) {
        List<AgentMessage> next = new ArrayList<>(current);
        next.add(message);
        return next;
    }

    private static boolean hasToolMessage(List<AgentMessage> transcript, String toolCallId) {
        for (AgentMessage message : transcript) {
            if ("tool".equals(message.role()) && Objects.equals(message.toolCallId(), toolCallId)) {
                return true;
            }
        }
        return false;
    }

    private static String guardrailEventType(String reason) {
        if ("loop_detected".equals(reason)) {
            return "agent.loop_stopped";
        }
        if (reason != null && reason.endsWith("_exceeded")) {
            return "agent.budget_exceeded";
        }
        return "agent.guardrail.triggered";
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
