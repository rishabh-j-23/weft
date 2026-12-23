package dev.weft.agent;

import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.engine.Advancer;
import dev.weft.engine.Expressions;
import dev.weft.engine.StepLifecycleService;
import dev.weft.engine.StepResult;
import dev.weft.executor.LlmException;
import dev.weft.run.RunRow;
import dev.weft.run.StepRow;
import dev.weft.tool.JsonSchemaValidator;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolDefinition;
import dev.weft.tool.ToolException;
import dev.weft.tool.ToolExecutor;
import dev.weft.tool.ToolRegistry;
import dev.weft.workflow.AgentConfig;
import dev.weft.workflow.ApprovalConfig;
import dev.weft.workflow.StepDefinition;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Executes one durable {@code agent} step: a bounded tool-calling loop whose transcript,
 * tool calls, approvals and usage live in PostgreSQL.
 *
 * <p>The worker executes the loop turn by turn, but every durable transition is a
 * separate fenced transaction (see {@link AgentPersistenceService}). A crash between
 * any two transitions is recovered by re-claiming the step after the lease expires:
 *
 * <ul>
 *   <li>an assistant turn is persisted together with the tool-call rows, so model
 *       output is never lost or asked for twice;</li>
 *   <li>a tool call row is inserted with its stable idempotency key
 *       ({@code <runId>:<stepKey>:<toolCallId>}) before the tool executes, and a call
 *       left {@code RUNNING} by a dead worker is re-executed with the same key;</li>
 *   <li>a tool result is committed together with its {@code tool} transcript message,
 *       so the model never sees a half-applied turn;</li>
 *   <li>approval-gated calls park the whole run in {@code WAITING_APPROVAL}; a human
 *       decision (or timeout) marks the call and requeues the step, and the next worker
 *       claim resumes from the persisted transcript.</li>
 * </ul>
 *
 * <p>The executor never calls {@link StepLifecycleService#complete} or
 * {@link StepLifecycleService#fail} without holding the lease: all agent-table writes
 * are fenced first and a lost lease stops the loop immediately.
 */
public class AgentLoopExecutor {

    private static final Logger log = LoggerFactory.getLogger(AgentLoopExecutor.class);

    private enum CallOutcome {
        DONE,
        PARKED,
        LOST
    }

    private final WeftProperties properties;
    private final Expressions expressions;
    private final JsonCodec json;
    private final ToolRegistry tools;
    private final ToolExecutor toolExecutor;
    private final ToolCallingModel model;
    private final AgentPersistenceService persistence;
    private final StepLifecycleService lifecycle;

    public AgentLoopExecutor(WeftProperties properties, Expressions expressions, JsonCodec json,
                             ToolRegistry tools, ToolExecutor toolExecutor, ToolCallingModel model,
                             AgentPersistenceService persistence, StepLifecycleService lifecycle) {
        this.properties = properties;
        this.expressions = expressions;
        this.json = json;
        this.tools = tools;
        this.toolExecutor = toolExecutor;
        this.model = model;
        this.persistence = persistence;
        this.lifecycle = lifecycle;
    }

    public void execute(StepRow step, StepDefinition definition, Map<String, Object> root, RunRow run,
                        String workerId) {
        long startedNanos = System.nanoTime();
        AgentConfig config = definition.agent();
        if (config == null) {
            failSafely(step, workerId, "Agent step '" + step.stepKey() + "' has no agent configuration", false, startedNanos);
            return;
        }
        String modelName = config.model() == null || config.model().isBlank()
                ? properties.llm().defaultModel()
                : config.model().trim();

        String systemText;
        String promptText;
        try {
            systemText = config.system() == null || config.system().isBlank()
                    ? "" : expressions.render(config.system(), root);
            promptText = expressions.render(config.prompt() == null ? "" : config.prompt(), root);
        } catch (RuntimeException e) {
            failSafely(step, workerId, "Unable to render agent prompt: " + Advancer.rootMessage(e), false, startedNanos);
            return;
        }

        Map<String, ToolDefinition> allowed = new LinkedHashMap<>();
        List<ToolDefinition> toolDefinitions = new ArrayList<>();
        for (String name : config.toolsOrEmpty()) {
            ToolDefinition tool = tools.findDefinition(name).orElse(null);
            if (tool == null) {
                failSafely(step, workerId, "Agent step '" + step.stepKey()
                        + "' references unknown tool '" + name + "'", false, startedNanos);
                return;
            }
            if (allowed.putIfAbsent(tool.name(), tool) == null) {
                toolDefinitions.add(tool);
            }
        }

        AgentMessage systemMessage = systemText.isBlank() ? null : AgentMessage.system(systemText);
        AgentMessage userMessage = AgentMessage.user(promptText);

        try {
            Optional<AgentPersistenceService.Session> boot = persistence.bootstrap(step, workerId, modelName,
                    systemMessage, userMessage, config.maxTurnsOrDefault(), config.maxToolCallsOrDefault());
            if (boot.isEmpty()) {
                return;
            }
            AgentPersistenceService.Session session = boot.get();

            while (true) {
                AgentState state = session.state();
                List<AgentToolCall> calls = session.calls();

                // Crash between persisting the terminal agent state and committing the
                // step row: finish the step transition now (fenced by lifecycle).
                if (AgentState.COMPLETED.equals(state.status())) {
                    lifecycle.complete(step, workerId, result(state, elapsedMs(startedNanos)));
                    return;
                }
                if (AgentState.FAILED.equals(state.status())) {
                    failSafely(step, workerId, state.stopReason() == null ? "Agent step failed" : state.stopReason(),
                            false, startedNanos);
                    return;
                }

                // 1. Deliver every tool call that does not yet have a tool message in the
                //    transcript (denials, expiries, failures, crash recovery), then execute
                //    the next runnable call. Mutations are fenced; reload after each one.
                boolean mutated = false;
                boolean stop = false;
                for (AgentToolCall call : calls) {
                    if (hasToolMessage(state.transcript(), call.toolCallId())) {
                        continue;
                    }
                    AgentToolCall fresh = call;
                    if (AgentToolCall.DENIED.equals(call.status()) || AgentToolCall.EXPIRED.equals(call.status())
                            || AgentToolCall.FAILED.equals(call.status())) {
                        String error = call.error() == null ? "Tool call did not run" : call.error();
                        boolean ok = persistence.appendToolResult(step, workerId, call,
                                toolError(call.toolCallId(), call.toolName(), error));
                        mutated = ok;
                        stop = !ok;
                        break;
                    }
                    if (AgentToolCall.SUCCEEDED.equals(call.status())) {
                        // Defensive healing: finishToolCall writes the result and transcript
                        // in one transaction, so this is only reachable for legacy rows.
                        boolean ok = persistence.appendToolResult(step, workerId, call,
                                toolSuccess(call.toolCallId(), call.toolName(), call.result()));
                        mutated = ok;
                        stop = !ok;
                        break;
                    }
                    if (AgentToolCall.AWAITING_APPROVAL.equals(call.status())) {
                        // A claimed RUNNING agent step still holding an unresolved approval:
                        // park it again rather than executing without a decision.
                        ApprovalConfig policy = config.approvalFor(call.toolName());
                        persistence.parkForToolApproval(step, workerId, fresh,
                                approvalPrompt(policy, fresh, root),
                                policy == null ? 3600 : policy.timeoutOrDefault());
                        stop = true;
                        break;
                    }
                    // NEW, APPROVED or RUNNING (worker crashed mid-call): run it.
                    CallOutcome outcome = executeToolCall(step, config, run, root, workerId, fresh, allowed);
                    if (outcome != CallOutcome.DONE) {
                        stop = true;
                        break;
                    }
                    mutated = true;
                    break;
                }
                if (stop) {
                    return;
                }
                if (mutated) {
                    session = refresh(step);
                    continue;
                }

                // 2. All tool calls have been delivered. Enforce budgets before asking the
                //    model for another turn.
                if (state.turnCount() >= config.maxTurnsOrDefault()) {
                    throw new GuardrailException("max_turns_exceeded",
                            "Agent reached maxTurns (" + config.maxTurnsOrDefault() + ") without a final answer",
                            Map.of("turns", state.turnCount(), "maxTurns", config.maxTurnsOrDefault()));
                }
                if (config.maxTotalTokens() != null && totalTokens(state) >= config.maxTotalTokens()) {
                    throw new GuardrailException("token_budget_exceeded",
                            "Agent token budget exhausted (" + totalTokens(state) + "/" + config.maxTotalTokens() + ")",
                            Map.of("tokens", totalTokens(state), "limit", config.maxTotalTokens()));
                }
                if (config.maxCostMicros() != null && state.costMicros() >= config.maxCostMicros()) {
                    throw new GuardrailException("cost_budget_exceeded",
                            "Agent cost budget exhausted (" + state.costMicros() + "/" + config.maxCostMicros() + " micros)",
                            Map.of("costMicros", state.costMicros(), "limit", config.maxCostMicros()));
                }

                // 3. One model round trip. The engine, not the adapter, owns the loop.
                AgentModelRequest request = new AgentModelRequest(modelName, state.transcript(), toolDefinitions,
                        config.temperatureOrDefault(), config.maxTokensOrDefault());
                AgentModelResponse response = model.complete(request);
                if (response == null || response.message() == null) {
                    throw new GuardrailException("empty_model_response",
                            "Agent model returned no message for step '" + step.stepKey() + "'", Map.of());
                }

                List<ToolCall> requested = sanitizeToolCalls(response.message().toolCalls(), calls);
                AgentMessage assistant = requested.isEmpty()
                        ? AgentMessage.assistant(response.message().content())
                        : AgentMessage.assistantToolCalls(response.message().content(), requested);
                String responseModel = response.model() == null || response.model().isBlank()
                        ? modelName : response.model();
                boolean recorded = persistence.recordAssistantTurn(step, workerId, assistant, requested,
                        responseModel, response.promptTokens(), response.completionTokens(), response.costMicros());
                if (!recorded) {
                    return;
                }
                session = refresh(step);
                state = session.state();
                calls = session.calls();

                if (state.toolCallCount() > config.maxToolCallsOrDefault()) {
                    throw new GuardrailException("max_tool_calls_exceeded",
                            "Agent requested " + state.toolCallCount() + " tool calls (maxToolCalls="
                                    + config.maxToolCallsOrDefault() + ")",
                            Map.of("toolCalls", state.toolCallCount(), "maxToolCalls", config.maxToolCallsOrDefault()));
                }
                if (config.maxTotalTokens() != null && totalTokens(state) > config.maxTotalTokens()) {
                    throw new GuardrailException("token_budget_exceeded",
                            "Agent token budget exceeded (" + totalTokens(state) + "/" + config.maxTotalTokens() + ")",
                            Map.of("tokens", totalTokens(state), "limit", config.maxTotalTokens()));
                }
                if (config.maxCostMicros() != null && state.costMicros() > config.maxCostMicros()) {
                    throw new GuardrailException("cost_budget_exceeded",
                            "Agent cost budget exceeded (" + state.costMicros() + "/" + config.maxCostMicros() + " micros)",
                            Map.of("costMicros", state.costMicros(), "limit", config.maxCostMicros()));
                }

                if (requested.isEmpty()) {
                    // Final answer: validate JSON shape / output schema before committing.
                    Object output;
                    String stopReason;
                    if (config.expectJsonEffective()) {
                        OutputValidation validation = validateOutput(config, assistant.content());
                        if (!validation.valid()) {
                            if (state.turnCount() >= config.maxTurnsOrDefault()) {
                                throw new GuardrailException("invalid_output",
                                        "Agent final answer failed output validation after "
                                                + state.turnCount() + " turn(s): " + validation.error(),
                                        Map.of("error", truncate(validation.error(), 500), "turns", state.turnCount()));
                            }
                            boolean ok = persistence.recordOutputFeedback(step, workerId,
                                    AgentMessage.user(validation.feedback()), validation.error());
                            if (!ok) {
                                return;
                            }
                            session = refresh(step);
                            continue;
                        }
                        output = validation.output();
                        stopReason = config.outputSchema() != null ? "schema_output" : "json_output";
                    } else {
                        output = assistant.content();
                        stopReason = "final_answer";
                    }
                    boolean completed = persistence.complete(step, workerId, output, stopReason);
                    if (!completed) {
                        return;
                    }
                    AgentState finished = persistence.state(step.id());
                    lifecycle.complete(step, workerId, result(finished == null ? state : finished,
                            elapsedMs(startedNanos)));
                    return;
                }

                // 4. Loop detection: the same tool with identical arguments repeated beyond
                //    maxIdenticalToolCalls means the model is stuck.
                detectLoop(calls, config.maxIdenticalToolCallsOrDefault());
                // Otherwise go around: the next iteration executes the newly requested calls.
            }
        } catch (GuardrailException e) {
            try {
                persistence.recordGuardrail(step, workerId, e.reason, e.getMessage(), e.extra);
            } catch (RuntimeException persistenceFailure) {
                log.warn("Could not persist agent guardrail for step {}: {}", step.id(), persistenceFailure.getMessage());
            }
            failSafely(step, workerId, e.getMessage(), false, startedNanos);
        } catch (LlmException e) {
            failSafely(step, workerId, e.getMessage(), e.retryable(), startedNanos);
        } catch (RuntimeException e) {
            log.error("Agent step {} crashed unexpectedly", step.id(), e);
            failSafely(step, workerId, "Unexpected agent error: " + Advancer.rootMessage(e), false, startedNanos);
        }
    }

    private CallOutcome executeToolCall(StepRow step, AgentConfig config, RunRow run, Map<String, Object> root,
                                        String workerId, AgentToolCall call, Map<String, ToolDefinition> allowed) {
        long startedNanos = System.nanoTime();
        ToolDefinition tool = allowed.get(call.toolName());
        if (tool == null) {
            String error = "Tool '" + call.toolName() + "' is not available to this agent (allowed: "
                    + (allowed.isEmpty() ? "none" : String.join(", ", allowed.keySet())) + ")";
            return finish(step, workerId, call, AgentToolCall.FAILED, null, error, elapsedMs(startedNanos));
        }
        Map<String, Object> arguments = call.arguments() == null ? Map.of() : call.arguments();
        List<String> schemaErrors = JsonSchemaValidator.errors(tool.inputSchema(), arguments);
        if (!schemaErrors.isEmpty()) {
            String error = "Invalid arguments for tool '" + call.toolName() + "': " + String.join("; ", schemaErrors);
            return finish(step, workerId, call, AgentToolCall.FAILED, null, error, elapsedMs(startedNanos));
        }

        ApprovalConfig policy = config.approvalFor(call.toolName());
        if (policy != null && AgentToolCall.NEW.equals(call.status())) {
            boolean parked = persistence.parkForToolApproval(step, workerId, call,
                    approvalPrompt(policy, call, root), policy.timeoutOrDefault());
            return parked ? CallOutcome.PARKED : CallOutcome.LOST;
        }

        // APPROVED calls, calls that need no approval, and RUNNING calls reclaimed from
        // a crashed worker all execute here. The latter reuse the persisted idempotency
        // key, so downstream side effects are deduplicated by the tool.
        if (!persistence.markToolRunning(step, workerId, call.toolCallId())) {
            return CallOutcome.LOST;
        }
        StepContext context = new StepContext(json, run.id(), run.workflowName(), run.workflowVersion(),
                step.stepKey(), step.attempt(), run.input(), committedOutputs(run.context()),
                properties.baseUrl(), call.toolCallId(), call.toolName());
        try {
            StepResult result = toolExecutor.executeTool(call.toolName(), arguments, context);
            return finish(step, workerId, call, AgentToolCall.SUCCEEDED, result.output(), null,
                    elapsedMs(startedNanos));
        } catch (ToolException e) {
            return finish(step, workerId, call, AgentToolCall.FAILED, null,
                    e.getMessage() == null ? "Tool call failed" : e.getMessage(), elapsedMs(startedNanos));
        } catch (RuntimeException e) {
            return finish(step, workerId, call, AgentToolCall.FAILED, null,
                    "Tool '" + call.toolName() + "' failed: " + Advancer.rootMessage(e), elapsedMs(startedNanos));
        }
    }

    /**
     * Persists a tool-call outcome and its transcript message in one fenced transaction.
     */
    private CallOutcome finish(StepRow step, String workerId, AgentToolCall call, String status, Object result,
                               String error, long durationMs) {
        AgentMessage message = AgentToolCall.SUCCEEDED.equals(status)
                ? toolSuccess(call.toolCallId(), call.toolName(), result)
                : toolError(call.toolCallId(), call.toolName(),
                error == null ? "Tool call failed" : error);
        boolean ok = persistence.finishToolCall(step, workerId, call, status, result, error, durationMs, message);
        return ok ? CallOutcome.DONE : CallOutcome.LOST;
    }

    private AgentPersistenceService.Session refresh(StepRow step) {
        AgentState state = persistence.state(step.id());
        if (state == null) {
            throw new IllegalStateException("Agent state disappeared for step " + step.id());
        }
        return new AgentPersistenceService.Session(state, persistence.calls(step.id()));
    }

    private OutputValidation validateOutput(AgentConfig config, String content) {
        String trimmed = content == null ? "" : content.trim();
        Optional<Object> parsed = json.tryParseJson(trimmed);
        String error;
        if (parsed.isEmpty() || !(parsed.get() instanceof Map<?, ?>)) {
            error = "final answer must be a JSON object";
        } else {
            Object value = json.normalize(parsed.get());
            List<String> errors = config.outputSchema() == null
                    ? List.of() : JsonSchemaValidator.errors(config.outputSchema(), value);
            if (errors.isEmpty()) {
                return new OutputValidation(true, value, null, null);
            }
            error = String.join("; ", errors);
        }
        String feedback = "Your previous answer was rejected: " + error
                + ". Reply again with only a valid JSON object"
                + (config.outputSchema() == null ? "." : " matching the required output schema.");
        return new OutputValidation(false, null, error, feedback);
    }

    private void detectLoop(List<AgentToolCall> calls, int limit) {
        Map<String, List<AgentToolCall>> bySignature = new LinkedHashMap<>();
        for (AgentToolCall call : calls) {
            String signature = call.toolName() + "\u0000" + json.write(call.arguments());
            bySignature.computeIfAbsent(signature, key -> new ArrayList<>()).add(call);
        }
        for (List<AgentToolCall> identical : bySignature.values()) {
            if (identical.size() > limit) {
                AgentToolCall last = identical.get(identical.size() - 1);
                throw new GuardrailException("loop_detected",
                        "Agent repeated tool '" + last.toolName() + "' with identical arguments " + identical.size()
                                + " times (limit " + limit + "); stopping to avoid a loop",
                        Map.of("tool", last.toolName(),
                                "toolCallId", last.toolCallId(),
                                "idempotencyKey", last.idempotencyKey(),
                                "identicalCalls", identical.size(),
                                "limit", limit));
            }
        }
    }

    /**
     * Ensures every requested tool call has a unique, non-blank id so it can be used as
     * part of the durable idempotency key and referenced by the matching tool message.
     */
    private List<ToolCall> sanitizeToolCalls(List<ToolCall> proposed, List<AgentToolCall> existing) {
        if (proposed == null || proposed.isEmpty()) {
            return List.of();
        }
        Set<String> used = new HashSet<>();
        for (AgentToolCall call : existing) {
            used.add(call.toolCallId());
        }
        List<ToolCall> result = new ArrayList<>();
        int sequence = existing.size() + 1;
        for (ToolCall call : proposed) {
            if (call == null) {
                continue;
            }
            String id = call.id() == null ? "" : call.id().trim();
            if (id.length() > 120) {
                id = id.substring(0, 120);
            }
            if (id.isEmpty() || used.contains(id)) {
                String candidate;
                do {
                    candidate = "call-" + sequence++;
                } while (used.contains(candidate));
                id = candidate;
            }
            used.add(id);
            result.add(new ToolCall(id, call.name(), call.arguments()));
        }
        return result;
    }

    private AgentMessage toolSuccess(String toolCallId, String toolName, Object result) {
        String content = result instanceof String text ? text : json.write(result == null ? Map.of() : result);
        return AgentMessage.tool(toolCallId, toolName, content);
    }

    private AgentMessage toolError(String toolCallId, String toolName, String error) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", false);
        payload.put("error", error == null ? "Tool call failed" : truncate(error, 1500));
        return AgentMessage.tool(toolCallId, toolName, json.write(payload));
    }

    private String approvalPrompt(ApprovalConfig policy, AgentToolCall call, Map<String, Object> root) {
        String template = policy != null && policy.description() != null && !policy.description().isBlank()
                ? policy.description()
                : "Approve tool call '" + call.toolName() + "' with arguments "
                + truncate(json.write(call.arguments()), 300) + "?";
        try {
            return truncate(expressions.render(template, root), 1000);
        } catch (RuntimeException e) {
            return truncate(template, 1000);
        }
    }

    private StepResult result(AgentState state, long durationMs) {
        return new StepResult(state.finalOutput(), durationMs, state.model(), state.promptTokens(),
                state.completionTokens(), state.costMicros());
    }

    private void failSafely(StepRow step, String workerId, String error, boolean retryable, long startedNanos) {
        double jitter = ThreadLocalRandom.current().nextDouble(0.8, 1.2);
        try {
            lifecycle.fail(step, workerId, safeError(error), retryable, elapsedMs(startedNanos), jitter);
        } catch (RuntimeException e) {
            log.error("Failed to persist agent failure for step {}; the lease reaper will recover it", step.id(), e);
        }
    }

    private static boolean hasToolMessage(List<AgentMessage> transcript, String toolCallId) {
        for (AgentMessage message : transcript) {
            if ("tool".equals(message.role()) && toolCallId != null && toolCallId.equals(message.toolCallId())) {
                return true;
            }
        }
        return false;
    }

    private static long totalTokens(AgentState state) {
        return (long) state.promptTokens() + state.completionTokens();
    }

    private static Map<String, Object> committedOutputs(Map<String, Object> context) {
        Map<String, Object> outputs = new LinkedHashMap<>();
        Object steps = context == null ? null : context.get("steps");
        if (steps instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> stepEntry && stepEntry.containsKey("output")) {
                    outputs.put(String.valueOf(entry.getKey()), stepEntry.get("output"));
                }
            }
        }
        return outputs;
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    private static String safeError(String error) {
        if (error == null || error.isBlank()) {
            return "Agent step failed without an error message";
        }
        String flat = error.replaceAll("[\\r\\n\\t]+", " ").trim();
        return flat.length() <= 600 ? flat : flat.substring(0, 600) + "...";
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    private record OutputValidation(boolean valid, Object output, String error, String feedback) {
    }

    private static final class GuardrailException extends RuntimeException {

        private final String reason;
        private final Map<String, Object> extra;

        private GuardrailException(String reason, String message, Map<String, Object> extra) {
            super(message);
            this.reason = reason;
            this.extra = extra == null ? Map.of() : new HashMap<>(extra);
        }
    }
}
