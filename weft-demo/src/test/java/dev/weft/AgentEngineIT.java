package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;

import dev.weft.agent.AgentLoopExecutor;
import dev.weft.agent.AgentMessage;
import dev.weft.agent.AgentModelRequest;
import dev.weft.agent.AgentModelResponse;
import dev.weft.agent.AgentPersistenceService;
import dev.weft.agent.AgentStateStore;
import dev.weft.agent.AgentToolCall;
import dev.weft.agent.AgentToolCallStore;
import dev.weft.agent.ToolCall;
import dev.weft.agent.ToolCallingModel;
import dev.weft.common.JsonCodec;
import dev.weft.engine.StepLifecycleService;
import dev.weft.executor.LlmException;
import dev.weft.run.CreateRunRequest;
import dev.weft.run.RunRow;
import dev.weft.run.RunService;
import dev.weft.run.RunStatus;
import dev.weft.run.RunStore;
import dev.weft.run.RunViews.AttemptDetail;
import dev.weft.run.RunViews.EventDetail;
import dev.weft.run.RunViews.RunDetail;
import dev.weft.run.RunViews.StepDetail;
import dev.weft.run.StepRow;
import dev.weft.run.StepStatus;
import dev.weft.support.AbstractEngineIT;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolDefinition;
import dev.weft.tool.ToolRegistry;
import dev.weft.workflow.AgentConfig;
import dev.weft.workflow.ApprovalConfig;
import dev.weft.workflow.RetryPolicy;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import dev.weft.workflow.WorkflowDefinition;
import dev.weft.workflow.WorkflowService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * Deterministic durable-agent engine tests with the background worker disabled.
 * Steps are claimed and driven explicitly, the tool-calling model is a scripted
 * queue, and failures are simulated by expiring leases or approval deadlines in
 * PostgreSQL - the same technique {@code EngineIT} uses for the rest of the engine.
 */
@Import(AgentEngineIT.ScriptedModelConfiguration.class)
class AgentEngineIT extends AbstractEngineIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class ScriptedModelConfiguration {
        @Bean
        ScriptedModel scriptedModel() {
            return new ScriptedModel();
        }
    }

    /**
     * Deterministic tool-calling model for tests. Each {@code enqueue} is consumed by
     * one model round trip; every request is recorded for assertions.
     */
    static final class ScriptedModel implements ToolCallingModel {

        private final ArrayDeque<Function<AgentModelRequest, AgentModelResponse>> queue = new ArrayDeque<>();
        private final List<AgentModelRequest> requests = new CopyOnWriteArrayList<>();

        void reset() {
            queue.clear();
            requests.clear();
        }

        void enqueue(AgentMessage message) {
            enqueue(message, 10, 5, 1L);
        }

        void enqueue(AgentMessage message, int promptTokens, int completionTokens, long costMicros) {
            queue.add(request -> new AgentModelResponse(message, "scripted/test", promptTokens, completionTokens,
                    costMicros));
        }

        void enqueueFinal(String content) {
            enqueue(AgentMessage.assistant(content));
        }

        void enqueueToolCall(String id, String name, Map<String, Object> arguments) {
            enqueue(AgentMessage.assistantToolCalls("", List.of(new ToolCall(id, name, arguments))));
        }

        @Override
        public AgentModelResponse complete(AgentModelRequest request) {
            requests.add(request);
            Function<AgentModelRequest, AgentModelResponse> next = queue.poll();
            if (next == null) {
                throw new LlmException("No scripted model response left", false);
            }
            return next.apply(request);
        }

        List<AgentModelRequest> requests() {
            return List.copyOf(requests);
        }
    }

    @Autowired
    RunService runs;
    @Autowired
    RunStore runStore;
    @Autowired
    StepLifecycleService lifecycle;
    @Autowired
    WorkflowService workflows;
    @Autowired
    AgentLoopExecutor agentLoop;
    @Autowired
    AgentPersistenceService persistence;
    @Autowired
    AgentStateStore agentStates;
    @Autowired
    AgentToolCallStore agentToolCalls;
    @Autowired
    ToolRegistry tools;
    @Autowired
    ScriptedModel model;
    @Autowired
    JsonCodec json;

    @BeforeEach
    void resetModel() {
        model.reset();
    }

    /* ------------------------------------------------------------------ helpers */

    private static String unique(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
    }

    private StepDefinition agentDefinition(AgentConfig config) {
        return new StepDefinition("resolve", "Resolve", StepType.AGENT, null,
                new RetryPolicy(2, 10L, 2.0, 1000L), null, null, null, null, config);
    }

    private UUID createRun(String suffix, AgentConfig config) {
        String name = "agent-engine-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8);
        workflows.register(new WorkflowDefinition(name, "agent engine test",
                List.of(agentDefinition(config))));
        return runs.create(new CreateRunRequest(name, Map.of("orderId", "ORD-1042", "amount", 199)),
                "agent-engine-" + UUID.randomUUID(), "requester").run().id();
    }

    private StepDefinition definition(UUID runId) {
        return runStore.findById(runId).orElseThrow().definition().steps().get(0);
    }

    private static Map<String, Object> root(RunRow run, StepRow step) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("input", run.input());
        root.put("steps", run.context().getOrDefault("steps", Map.of()));
        Map<String, Object> runMeta = new LinkedHashMap<>();
        runMeta.put("id", run.id().toString());
        runMeta.put("workflow", run.workflowName());
        runMeta.put("version", run.workflowVersion());
        runMeta.put("attempt", step.attempt());
        root.put("run", runMeta);
        root.put("attempt", step.attempt());
        root.put("baseUrl", "http://localhost");
        return root;
    }

    /**
     * Claims the single agent step with the isAssignment worker and executes one
     * worker pass of the durable loop, mirroring what WorkerLoop.executeAgent does.
     */
    private StepRow runPass(UUID runId, String worker) {
        StepRow step = lifecycle.claim(worker).orElseThrow(() -> new AssertionError("expected a claimable step"));
        RunRow run = runStore.findById(runId).orElseThrow();
        agentLoop.execute(step, definition(runId), root(run, step), run, worker);
        return step;
    }

    private static StepDetail step(RunDetail detail, String key) {
        return detail.steps().stream().filter(s -> s.key().equals(key)).findFirst().orElseThrow();
    }

    private static List<String> eventTypes(RunDetail detail) {
        return detail.events().stream().map(EventDetail::type).toList();
    }

    private static Map<String, Object> event(RunDetail detail, String type) {
        return detail.events().stream().filter(e -> e.type().equals(type)).map(EventDetail::payload)
                .findFirst().orElseThrow(() -> new AssertionError("missing event " + type + " in " + eventTypes(detail)));
    }

    private String typedTool(String name, Map<String, Object> schema) {
        tools.register(new ToolDefinition(name, "test tool", schema, true,
                (context, arguments) -> Map.of("tool", name, "args", arguments)));
        return name;
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        schema.put("additionalProperties", false);
        return schema;
    }

    /* ------------------------------------------------------- durability tests */

    @Test
    void runningToolCallReclaimedAfterLeaseExpiryReusesItsIdempotencyKeyAndDeduplicatesTheSideEffect()
            throws Exception {
        String toolName = unique("charge");
        Map<String, AtomicInteger> invocations = new ConcurrentHashMap<>();
        Map<String, String> ledger = new ConcurrentHashMap<>();
        tools.register(new ToolDefinition(toolName, "idempotent charge",
                objectSchema(Map.of("orderId", Map.of("type", "string")), List.of("orderId")), true,
                (context, arguments) -> {
                    invocations.computeIfAbsent(context.idempotencyKey(), key -> new AtomicInteger()).incrementAndGet();
                    String chargeId = ledger.computeIfAbsent(context.idempotencyKey(), key -> "CH-" + (ledger.size() + 1));
                    return Map.of("chargeId", chargeId, "orderId", arguments.get("orderId"));
                }));

        AgentConfig config = AgentConfig.builder().system("s").prompt("charge {{ input.orderId }}")
                .tools(toolName).maxTurns(5).maxToolCalls(4).build();
        UUID runId = createRun("crash", config);
        StepRow first = lifecycle.claim("worker-1").orElseThrow();
        RunRow run = runStore.findById(runId).orElseThrow();

        // Worker 1 records the model turn and starts the tool call, then "dies" mid-call.
        assertThat(persistence.bootstrap(first, "worker-1", "scripted", AgentMessage.system("s"),
                AgentMessage.user("charge"), 5, 4)).isPresent();
        ToolCall requested = new ToolCall("call-1", toolName, Map.of("orderId", "ORD-1042"));
        assertThat(persistence.recordAssistantTurn(first, "worker-1",
                AgentMessage.assistantToolCalls("", List.of(requested)), List.of(requested),
                "scripted", 12, 6, 2L)).isTrue();
        assertThat(persistence.markToolRunning(first, "worker-1", "call-1")).isTrue();

        String key = runId + ":resolve:call-1";
        // Simulate the side effect having completed remotely just before the worker crashed.
        StepContext crashedContext = new StepContext(json, run.id(), run.workflowName(), run.workflowVersion(),
                "resolve", first.attempt(), run.input(), Map.of(), "http://localhost", "call-1", toolName);
        Object firstResult = tools.findDefinition(toolName).orElseThrow()
                .invoke(crashedContext, Map.of("orderId", "ORD-1042"));
        assertThat(ledger).containsOnlyKeys(key);
        assertThat(invocations.get(key).get()).isEqualTo(1);
        String originalChargeId = json.convertMap(firstResult).get("chargeId").toString();

        // Lease expires; the reaper requeues the step without touching the agent transcript.
        jdbc.sql("UPDATE step_runs SET lease_expires_at = now() - interval '5 seconds' WHERE id = ?")
                .param(first.id()).update();
        assertThat(lifecycle.recoverExpiredLeases()).isEqualTo(1);
        assertThat(runs.get(runId).status()).isEqualTo(RunStatus.RUNNING);

        model.enqueueFinal("charge complete");
        StepRow reclaimed = lifecycle.claim("worker-2").orElseThrow();
        assertThat(reclaimed.attempt()).isEqualTo(2);
        RunRow runAfter = runStore.findById(runId).orElseThrow();
        agentLoop.execute(reclaimed, definition(runId), root(runAfter, reclaimed), runAfter, "worker-2");

        RunDetail detail = runs.get(runId);
        assertThat(detail.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail resolve = step(detail, "resolve");
        assertThat(resolve.status()).isEqualTo(StepStatus.SUCCEEDED);
        assertThat(resolve.output()).isEqualTo("charge complete");
        assertThat(resolve.agent().turns()).isEqualTo(2);
        assertThat(resolve.agent().toolCalls()).hasSize(1);
        assertThat(resolve.agent().toolCalls().get(0).status()).isEqualTo("SUCCEEDED");
        assertThat(resolve.agent().toolCalls().get(0).idempotencyKey()).isEqualTo(key);
        assertThat(json.convertMap(resolve.agent().toolCalls().get(0).result()).get("chargeId"))
                .isEqualTo(originalChargeId);

        // The tool executed again with the same key, but the ledger kept one side effect.
        assertThat(invocations.get(key).get()).isEqualTo(2);
        assertThat(ledger).hasSize(1);
        List<String> attempts = detail.steps().get(0).attempts().stream().map(AttemptDetail::status).toList();
        assertThat(attempts).containsExactly("LEASE_EXPIRED", "SUCCEEDED");
        assertThat(eventTypes(detail)).contains("step.lease_expired", "agent.tool_call.completed", "agent.completed");
        assertThat(model.requests()).hasSize(1);
        assertThat(model.requests().get(0).messages()).anyMatch(m -> "tool".equals(m.role())
                && "call-1".equals(m.toolCallId()) && m.content().contains(originalChargeId));
    }

    @Test
    void parksForToolApprovalAndResumesAfterAnExternalApprovalDecision() {
        String toolName = unique("ship");
        tools.register(new ToolDefinition(toolName, "ship order",
                objectSchema(Map.of("orderId", Map.of("type", "string")), List.of("orderId")), true,
                (context, arguments) -> Map.of("shipped", true)));
        AgentConfig config = AgentConfig.builder().system("s").prompt("ship")
                .tools(toolName).maxTurns(5).maxToolCalls(4)
                .toolApproval(toolName, new ApprovalConfig("Ship {{ input.orderId }}?", 600)).build();
        UUID runId = createRun("approve", config);
        model.enqueueToolCall("call-1", toolName, Map.of("orderId", "ORD-1042"));
        model.enqueueFinal("shipped");

        StepRow step = runPass(runId, "worker-1");
        RunDetail parked = runs.get(runId);
        assertThat(parked.status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        StepDetail resolve = step(parked, "resolve");
        assertThat(resolve.status()).isEqualTo(StepStatus.WAITING_APPROVAL);
        assertThat(resolve.approvalPrompt()).isEqualTo("Ship ORD-1042?");
        AgentToolCall call = agentToolCalls.find(step.id(), "call-1").orElseThrow();
        assertThat(call.status()).isEqualTo(AgentToolCall.AWAITING_APPROVAL);
        assertThat(call.approvalExpiresAt()).isNotNull();
        assertThat(resolve.agent().toolCalls()).hasSize(1);
        assertThat(resolve.agent().toolCalls().get(0).status()).isEqualTo("AWAITING_APPROVAL");
        assertThat(eventTypes(parked)).contains("agent.tool_call.approval_requested");

        // Simulate the approval service: mark the call approved and requeue the step.
        jdbc.sql("UPDATE agent_tool_calls SET status = 'APPROVED', approved_by = 'reviewer', decided_at = now() " +
                        "WHERE step_run_id = ? AND tool_call_id = 'call-1'").params(step.id()).update();
        jdbc.sql("UPDATE agent_state SET status = 'RUNNING' WHERE step_run_id = ?").param(step.id()).update();
        jdbc.sql("UPDATE step_runs SET status = 'QUEUED', scheduled_at = now(), max_attempts = max_attempts + 2, " +
                        "lease_owner = NULL, lease_expires_at = NULL, approval_prompt = NULL, " +
                        "approval_expires_at = NULL WHERE id = ?").param(step.id()).update();
        jdbc.sql("UPDATE runs SET status = 'RUNNING' WHERE id = ?").param(runId).update();

        StepRow resumed = runPass(runId, "worker-2");
        RunDetail done = runs.get(runId);
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail finished = step(done, "resolve");
        assertThat(finished.output()).isEqualTo("shipped");
        assertThat(finished.agent().toolCalls().get(0).status()).isEqualTo("SUCCEEDED");
        assertThat(finished.agent().toolCalls().get(0).approvedBy()).isEqualTo("reviewer");
        assertThat(resumed.attempt()).isEqualTo(2);
        assertThat(model.requests()).hasSize(2);
        // The resumed model turn saw the persisted transcript including the assistant call.
        AgentModelRequest secondRequest = model.requests().get(1);
        assertThat(secondRequest.messages()).anyMatch(m -> "assistant".equals(m.role()) && m.hasToolCalls());
    }

    @Test
    void expiredToolApprovalIsFedBackToTheModelAndTheStepCompletesWithoutTheTool() {
        String toolName = unique("wire");
        AtomicInteger invocations = new AtomicInteger();
        tools.register(new ToolDefinition(toolName, "wire transfer",
                objectSchema(Map.of("orderId", Map.of("type", "string")), List.of("orderId")), true,
                (context, arguments) -> {
                    invocations.incrementAndGet();
                    return Map.of("wired", true);
                }));
        AgentConfig config = AgentConfig.builder().system("s").prompt("wire")
                .tools(toolName).maxTurns(5).maxToolCalls(4)
                .toolApproval(toolName, new ApprovalConfig("Wire {{ input.orderId }}?", 60)).build();
        UUID runId = createRun("expire", config);
        model.enqueueToolCall("call-1", toolName, Map.of("orderId", "ORD-1042"));
        model.enqueueFinal("wire skipped");

        StepRow step = runPass(runId, "worker-1");
        assertThat(runs.get(runId).status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        jdbc.sql("UPDATE step_runs SET approval_expires_at = now() - interval '1 second' WHERE id = ?")
                .param(step.id()).update();

        assertThat(lifecycle.expireApprovals()).isEqualTo(1);
        RunDetail afterExpiry = runs.get(runId);
        assertThat(afterExpiry.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(step(afterExpiry, "resolve").status()).isEqualTo(StepStatus.QUEUED);
        assertThat(agentToolCalls.find(step.id(), "call-1").orElseThrow().status()).isEqualTo(AgentToolCall.EXPIRED);
        assertThat(eventTypes(afterExpiry)).contains("agent.tool_call.approval_expired");

        runPass(runId, "worker-2");
        RunDetail done = runs.get(runId);
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail resolve = step(done, "resolve");
        assertThat(resolve.output()).isEqualTo("wire skipped");
        assertThat(resolve.agent().toolCalls().get(0).status()).isEqualTo("EXPIRED");
        assertThat(resolve.agent().toolCalls().get(0).error()).contains("timed out");
        assertThat(invocations).hasValue(0);
        assertThat(eventTypes(done)).contains("agent.tool_call.expired_fed_back", "agent.completed");
    }

    /* ---------------------------------------------------------- guardrails */

    @Test
    void maxTurnsStopsTheAgentAndManualRetryStartsAFreshDurableLoop() {
        String toolName = typedTool(unique("echo"), objectSchema(Map.of("value", Map.of("type", "integer")),
                List.of("value")));
        AgentConfig config = AgentConfig.builder().system("s").prompt("loop").tools(toolName)
                .maxTurns(1).maxToolCalls(5).build();
        UUID runId = createRun("turns", config);
        model.enqueueToolCall("call-1", toolName, Map.of("value", 1));

        StepRow step = runPass(runId, "worker-1");
        RunDetail failed = runs.get(runId);
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        StepDetail resolve = step(failed, "resolve");
        assertThat(resolve.status()).isEqualTo(StepStatus.FAILED);
        assertThat(resolve.error()).contains("maxTurns (1)");
        assertThat(resolve.agent().status()).isEqualTo("FAILED");
        assertThat(resolve.agent().turns()).isEqualTo(1);
        assertThat(resolve.agent().toolCallCount()).isEqualTo(1);
        assertThat(eventTypes(failed)).contains("agent.budget_exceeded", "agent.guardrail.triggered", "run.failed");
        assertThat(event(failed, "agent.budget_exceeded")).containsEntry("reason", "max_turns_exceeded");
        assertThat(agentStates.find(step.id()).orElseThrow().status()).isEqualTo("FAILED");

        // Manual retry clears the failed agent transcript/tool rows so a new loop can start.
        RunDetail retried = runs.retryFailedStep(runId, "admin");
        assertThat(retried.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(agentStates.find(step.id())).isEmpty();
        assertThat(agentToolCalls.findByStepId(step.id())).isEmpty();
        assertThat(eventTypes(retried)).contains("step.retry_requested");

        model.enqueueFinal("recovered");
        runPass(runId, "worker-2");
        RunDetail done = runs.get(runId);
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail finished = step(done, "resolve");
        assertThat(finished.attempt()).isEqualTo(2);
        assertThat(finished.output()).isEqualTo("recovered");
        assertThat(finished.agent().turns()).isEqualTo(1);
        assertThat(finished.agent().toolCallCount()).isZero();
    }

    @Test
    void loopDetectionStopsRepeatedIdenticalToolCalls() {
        String toolName = unique("repeat");
        AtomicInteger invocations = new AtomicInteger();
        tools.register(new ToolDefinition(toolName, "repeat", objectSchema(Map.of("value", Map.of("type", "integer")),
                List.of("value")), true, (context, arguments) -> {
            invocations.incrementAndGet();
            return Map.of("seen", invocations.get());
        }));
        AgentConfig config = AgentConfig.builder().system("s").prompt("repeat").tools(toolName)
                .maxTurns(8).maxToolCalls(10).maxIdenticalToolCalls(2).build();
        UUID runId = createRun("loop", config);
        model.enqueueToolCall("same", toolName, Map.of("value", 1));
        model.enqueueToolCall("same", toolName, Map.of("value", 1));
        model.enqueueToolCall("same", toolName, Map.of("value", 1));

        runPass(runId, "worker-1");
        RunDetail failed = runs.get(runId);
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        StepDetail resolve = step(failed, "resolve");
        assertThat(resolve.error()).contains("identical arguments 3 times (limit 2)");
        assertThat(resolve.agent().turns()).isEqualTo(3);
        assertThat(resolve.agent().toolCallCount()).isEqualTo(3);
        assertThat(resolve.agent().toolCalls()).hasSize(3);
        assertThat(invocations).hasValue(2);
        assertThat(eventTypes(failed)).contains("agent.loop_stopped", "agent.guardrail.triggered");
        assertThat(event(failed, "agent.loop_stopped"))
                .containsEntry("reason", "loop_detected")
                .containsEntry("tool", toolName)
                .containsEntry("limit", 2);
    }

    @Test
    void maxToolCallsRejectsATurnThatRequestsTooManyToolsBeforeAnyIsExecuted() {
        String toolName = unique("batch");
        AtomicInteger invocations = new AtomicInteger();
        tools.register(new ToolDefinition(toolName, "batch", objectSchema(Map.of("value", Map.of("type", "integer")),
                List.of("value")), true, (context, arguments) -> {
            invocations.incrementAndGet();
            return Map.of("ok", true);
        }));
        AgentConfig config = AgentConfig.builder().system("s").prompt("batch").tools(toolName)
                .maxTurns(6).maxToolCalls(1).build();
        UUID runId = createRun("maxcalls", config);
        model.enqueue(AgentMessage.assistantToolCalls("", List.of(
                new ToolCall("a", toolName, Map.of("value", 1)),
                new ToolCall("b", toolName, Map.of("value", 2)))));

        runPass(runId, "worker-1");
        RunDetail failed = runs.get(runId);
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        StepDetail resolve = step(failed, "resolve");
        assertThat(resolve.error()).contains("tool calls (maxToolCalls=1)").contains("2");
        assertThat(resolve.agent().toolCallCount()).isEqualTo(2);
        assertThat(invocations).hasValue(0);
        assertThat(event(failed, "agent.budget_exceeded")).containsEntry("reason", "max_tool_calls_exceeded");
    }

    @Test
    void tokenBudgetStopsTheAgentAfterTheTurnThatExceedsIt() {
        String toolName = typedTool(unique("tokens"), objectSchema(Map.of("value", Map.of("type", "integer")),
                List.of("value")));
        AgentConfig config = AgentConfig.builder().system("s").prompt("tokens").tools(toolName)
                .maxTurns(5).maxToolCalls(5).maxTotalTokens(20).build();
        UUID runId = createRun("tokens", config);
        model.enqueue(AgentMessage.assistant("final"), 15, 10, 3L);

        runPass(runId, "worker-1");
        RunDetail failed = runs.get(runId);
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        StepDetail resolve = step(failed, "resolve");
        assertThat(resolve.error()).contains("token budget exceeded (25/20)");
        assertThat(event(failed, "agent.budget_exceeded")).containsEntry("reason", "token_budget_exceeded");
        assertThat(resolve.agent().promptTokens()).isEqualTo(15);
        assertThat(resolve.agent().completionTokens()).isEqualTo(10);
    }

    @Test
    void costBudgetStopsTheAgentWhenEstimatedCostExceedsTheLimit() {
        String toolName = typedTool(unique("cost"), objectSchema(Map.of("value", Map.of("type", "integer")),
                List.of("value")));
        AgentConfig config = AgentConfig.builder().system("s").prompt("cost").tools(toolName)
                .maxTurns(5).maxToolCalls(5).maxCostMicros(2L).build();
        UUID runId = createRun("cost", config);
        model.enqueue(AgentMessage.assistant("final"), 5, 5, 3L);

        runPass(runId, "worker-1");
        RunDetail failed = runs.get(runId);
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(step(failed, "resolve").error()).contains("cost budget exceeded (3/2 micros)");
        assertThat(event(failed, "agent.budget_exceeded")).containsEntry("reason", "cost_budget_exceeded");
    }

    @Test
    void invalidArgumentsAreFedBackAsAToolErrorWithoutInvokingTheTool() {
        String toolName = unique("lookup");
        AtomicInteger invocations = new AtomicInteger();
        tools.register(new ToolDefinition(toolName, "lookup",
                objectSchema(Map.of("orderId", Map.of("type", "string", "pattern", "ORD-[A-Za-z0-9-]+")),
                        List.of("orderId")), true, (context, arguments) -> {
                    invocations.incrementAndGet();
                    return Map.of("ok", true);
                }));
        AgentConfig config = AgentConfig.builder().system("s").prompt("lookup").tools(toolName)
                .maxTurns(5).maxToolCalls(5).build();
        UUID runId = createRun("args", config);
        model.enqueueToolCall("call-1", toolName, Map.of("orderId", "BAD"));
        model.enqueueFinal("lookup failed, nothing done");

        runPass(runId, "worker-1");
        RunDetail done = runs.get(runId);
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail resolve = step(done, "resolve");
        assertThat(resolve.output()).isEqualTo("lookup failed, nothing done");
        assertThat(invocations).hasValue(0);
        assertThat(resolve.agent().toolCalls().get(0).status()).isEqualTo("FAILED");
        assertThat(resolve.agent().toolCalls().get(0).error())
                .contains("Invalid arguments for tool '" + toolName + "'").contains("must match pattern");
        assertThat(resolve.agent().transcript()).anyMatch(m -> "tool".equals(m.role())
                && m.content().contains("Invalid arguments") && m.content().contains("\"ok\":false"));
        assertThat(eventTypes(done)).contains("agent.tool_call.failed", "agent.tool_call.failed_fed_back");
        assertThat(model.requests()).hasSize(2);
    }

    @Test
    void unknownOrNotAllowedToolCallsAreFedBackWithoutExecutingAnything() {
        String allowed = typedTool(unique("allowed"), objectSchema(Map.of("value", Map.of("type", "integer")),
                List.of("value")));
        AgentConfig config = AgentConfig.builder().system("s").prompt("allowed").tools(allowed)
                .maxTurns(5).maxToolCalls(5).build();
        UUID runId = createRun("allowlist", config);
        model.enqueueToolCall("call-1", "delete_everything", Map.of());
        model.enqueueFinal("refused");

        runPass(runId, "worker-1");
        RunDetail done = runs.get(runId);
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail resolve = step(done, "resolve");
        assertThat(resolve.agent().toolCalls().get(0).status()).isEqualTo("FAILED");
        assertThat(resolve.agent().toolCalls().get(0).error()).contains("not available to this agent");
        // The model was only ever told about the allowlisted tool.
        assertThat(model.requests().get(0).tools()).extracting(ToolDefinition::name).containsExactly(allowed);
    }

    @Test
    void schemaInvalidFinalAnswerIsSentBackToTheModelUntilItValidates() {
        String toolName = typedTool(unique("schema"), objectSchema(Map.of("value", Map.of("type", "integer")),
                List.of("value")));
        Map<String, Object> outputSchema = objectSchema(Map.of("status", Map.of("type", "string")),
                List.of("status"));
        AgentConfig config = AgentConfig.builder().system("s").prompt("answer").tools(toolName)
                .maxTurns(5).maxToolCalls(5).expectJson(true).outputSchema(outputSchema).build();
        UUID runId = createRun("schema", config);
        model.enqueueFinal("not json");
        model.enqueueFinal("{\"status\":5}");
        model.enqueueFinal("{\"status\":\"ok\"}");

        runPass(runId, "worker-1");
        RunDetail done = runs.get(runId);
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail resolve = step(done, "resolve");
        assertThat(resolve.output()).isEqualTo(Map.of("status", "ok"));
        assertThat(resolve.agent().status()).isEqualTo("COMPLETED");
        assertThat(resolve.agent().stopReason()).isEqualTo("schema_output");
        assertThat(resolve.agent().turns()).isEqualTo(3);
        assertThat(resolve.agent().transcript()).anyMatch(m -> "user".equals(m.role())
                && m.content().contains("Your previous answer was rejected"));
        long invalidEvents = eventTypes(done).stream().filter("agent.output_invalid"::equals).count();
        assertThat(invalidEvents).isEqualTo(2);
        assertThat(model.requests()).hasSize(3);
    }

    @Test
    void invalidOutputOnTheLastAllowedTurnIsAFatalGuardrail() {
        String toolName = typedTool(unique("last"), objectSchema(Map.of("value", Map.of("type", "integer")),
                List.of("value")));
        AgentConfig config = AgentConfig.builder().system("s").prompt("answer").tools(toolName)
                .maxTurns(1).maxToolCalls(5).expectJson(true).build();
        UUID runId = createRun("invalid", config);
        model.enqueueFinal("not json");

        runPass(runId, "worker-1");
        RunDetail failed = runs.get(runId);
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        StepDetail resolve = step(failed, "resolve");
        assertThat(resolve.error()).contains("failed output validation").contains("JSON object");
        assertThat(resolve.agent().status()).isEqualTo("FAILED");
        assertThat(event(failed, "agent.guardrail.triggered")).containsEntry("reason", "invalid_output");
    }

    @Test
    void toolErrorIsFedBackWithoutFailingTheAgent() {
        String toolName = unique("fails");
        tools.register(new ToolDefinition(toolName, "fails",
                objectSchema(Map.of("value", Map.of("type", "integer")), List.of("value")), true,
                (context, arguments) -> {
                    throw new IllegalStateException("upstream exploded");
                }));
        AgentConfig config = AgentConfig.builder().system("s").prompt("call failing tool").tools(toolName)
                .maxTurns(5).maxToolCalls(5).build();
        UUID runId = createRun("toolerror", config);
        model.enqueueToolCall("call-1", toolName, Map.of("value", 1));
        model.enqueueFinal("the tool failed");

        runPass(runId, "worker-1");
        RunDetail done = runs.get(runId);
        assertThat(done.status()).isEqualTo(RunStatus.SUCCEEDED);
        StepDetail resolve = step(done, "resolve");
        assertThat(resolve.agent().toolCalls().get(0).status()).isEqualTo("FAILED");
        assertThat(resolve.agent().toolCalls().get(0).error()).contains("upstream exploded");
        assertThat(resolve.agent().transcript()).anyMatch(m -> "tool".equals(m.role())
                && m.content().contains("upstream exploded"));
    }
}
