package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.agent.AgentMessage;
import dev.weft.agent.AgentModelRequest;
import dev.weft.agent.AgentModelResponse;
import dev.weft.agent.MockAgentModel;
import dev.weft.agent.ToolCall;
import dev.weft.agent.ToolCallingModel;
import dev.weft.common.JsonCodec;
import dev.weft.demo.WeftDemoApplication;
import dev.weft.engine.WorkerLoop;
import dev.weft.executor.LlmPricing;
import dev.weft.support.TestEnvironment;
import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
import dev.weft.workflow.AgentConfig;
import dev.weft.workflow.dsl.Workflow;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Starts two complete weft-demo application contexts (two Tomcats, two WorkerLoops, two
 * schedulers) against the shared Testcontainers PostgreSQL and exercises multi-instance
 * mechanics through the real HTTP API:
 *
 * <ul>
 *   <li>instance A submits a run whose tool blocks on its first attempt;</li>
 *   <li>the lease is expired (simulating a stalled worker), the other instance's reaper
 *       requeues it and its worker runs attempt 2 to completion;</li>
 *   <li>the first worker is released afterwards and its late attempt-1 success is fenced
 *       out (stale-completions metric, final output from attempt 2, two attempts);</li>
 *   <li>both instances process a batch of runs concurrently without duplicate refunds;</li>
 *   <li>an approval parked on one instance is approved through the other instance.</li>
 * </ul>
 */
class MultiInstanceIT {

    private static final CountDownLatch FIRST_CALL_ENTERED = new CountDownLatch(1);
    private static final CountDownLatch RELEASE_FIRST_CALL = new CountDownLatch(1);
    private static final AtomicBoolean FIRST_CALL = new AtomicBoolean(true);
    private static final List<String> INVOCATIONS = Collections.synchronizedList(new ArrayList<>());

    private static final CountDownLatch AGENT_FIRST_CALL_ENTERED = new CountDownLatch(1);
    private static final CountDownLatch AGENT_RELEASE_FIRST_CALL = new CountDownLatch(1);
    private static final AtomicBoolean AGENT_FIRST_CALL = new AtomicBoolean(true);
    private static final List<String> AGENT_INVOCATIONS = Collections.synchronizedList(new ArrayList<>());
    private static final Map<String, String> AGENT_LEDGER = new ConcurrentHashMap<>();
    private static final AtomicInteger AGENT_LEDGER_WRITES = new AtomicInteger();

    public record BlockingAgentArgs(String orderId) {
    }

    /**
     * Delegates to the deterministic {@link MockAgentModel} for normal workflows, and acts as a
     * two-step scripted model for the {@code blocking_agent_tool} probe: request the tool once,
     * then answer with a final message after its result is in the transcript.
     */
    static final class ProbeToolCallingModel implements ToolCallingModel {

        private final MockAgentModel delegate;

        ProbeToolCallingModel(MockAgentModel delegate) {
            this.delegate = delegate;
        }

        @Override
        public AgentModelResponse complete(AgentModelRequest request) {
            boolean probe = request.tools().stream().anyMatch(tool -> "blocking_agent_tool".equals(tool.name()));
            if (!probe) {
                return delegate.complete(request);
            }
            boolean hasToolResult = request.messages().stream().anyMatch(message -> "tool".equals(message.role()));
            AgentMessage message = hasToolResult
                    ? AgentMessage.assistant("probe agent complete")
                    : AgentMessage.assistantToolCalls("", List.of(new ToolCall(
                    "probe-call-1", "blocking_agent_tool", Map.of("orderId", "ORD-1"))));
            return new AgentModelResponse(message, "probe/test", 10, 5, 1L);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @Configuration(proxyBeanMethods = false)
    static class ProbeConfiguration {

        @Bean
        Workflow blockingProbe() {
            return Workflow.named("multi-instance-blocking-probe")
                    .description("Test fixture: first tool call blocks until the latch is released.")
                    .step("call", s -> s.name("Call blocking tool")
                            .retry(2, 100, 2.0, 1000)
                            .tool("blocking_tool"))
                    .build();
        }

        @Bean
        BlockingProbeTools blockingProbeTools(Environment environment) {
            return new BlockingProbeTools(environment.getProperty("test.instance.id", "?"));
        }

        @Bean
        Workflow agentProbe() {
            return Workflow.named("multi-instance-agent-probe")
                    .description("Test fixture: durable agent whose first tool call blocks until the latch is released.")
                    .step("resolve", s -> s.name("Resolve with blocking agent tool")
                            .retry(2, 100, 2.0, 1000)
                            .agent(AgentConfig.builder()
                                    .system("You are a probe agent.")
                                    .prompt("Call blocking_agent_tool for {{ input.orderId }}.")
                                    .tools("blocking_agent_tool")
                                    .maxTurns(4)
                                    .maxToolCalls(2)
                                    .build()))
                    .build();
        }

        @Bean
        ToolCallingModel probeToolCallingModel(JsonCodec json, LlmPricing pricing) {
            return new ProbeToolCallingModel(new MockAgentModel(json, pricing));
        }
    }

    public static class BlockingProbeTools {

        private final String instance;

        BlockingProbeTools(String instance) {
            this.instance = instance;
        }

        @AgentTool(name = "blocking_tool", description = "Test tool: the first invocation blocks until released.")
        public Map<String, Object> blockOnce(StepContext context) throws InterruptedException {
            INVOCATIONS.add(instance + ":" + context.attempt());
            if (FIRST_CALL.compareAndSet(true, false)) {
                FIRST_CALL_ENTERED.countDown();
                if (!RELEASE_FIRST_CALL.await(20, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("blocking tool was never released");
                }
                return Map.of("call", "blocked-attempt");
            }
            return Map.of("call", "fast-attempt");
        }

        @AgentTool(name = "blocking_agent_tool",
                description = "Test tool: the first agent invocation blocks until released; side effects dedupe by idempotency key.")
        public Map<String, Object> blockAgentOnce(BlockingAgentArgs args, StepContext context) throws InterruptedException {
            AGENT_INVOCATIONS.add(instance + ":" + context.attempt() + ":" + context.idempotencyKey());
            // Side-effect ledger keyed by the persisted idempotency key. The first invocation
            // records the side effect, then blocks; a takeover replays the call with the same key.
            String sideEffect = AGENT_LEDGER.computeIfAbsent(context.idempotencyKey(), key -> {
                AGENT_LEDGER_WRITES.incrementAndGet();
                return "SE-" + AGENT_LEDGER_WRITES.get();
            });
            if (AGENT_FIRST_CALL.compareAndSet(true, false)) {
                AGENT_FIRST_CALL_ENTERED.countDown();
                if (!AGENT_RELEASE_FIRST_CALL.await(20, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("blocking agent tool was never released");
                }
                return Map.of("call", "blocked-attempt", "sideEffect", sideEffect);
            }
            return Map.of("call", "fast-attempt", "sideEffect", sideEffect);
        }
    }

    /* ------------------------------------------------------------------ helpers */

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException("No free port", e);
        }
    }

    private static ConfigurableApplicationContext startInstance(String instanceId, int port) {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=" + port,
                "--spring.datasource.url=" + TestEnvironment.POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + TestEnvironment.POSTGRES.getUsername(),
                "--spring.datasource.password=" + TestEnvironment.POSTGRES.getPassword(),
                "--weft.base-url=http://localhost:" + port,
                "--weft.worker.concurrency=1",
                "--weft.worker.poll-interval-ms=25",
                "--weft.worker.heartbeat-interval-ms=600000",
                "--weft.worker.reaper-interval-ms=100",
                "--weft.worker.lease-duration-ms=1500",
                "--weft.llm.provider=mock",
                "--test.instance.id=" + instanceId,
                "--spring.main.banner-mode=off"));
        return new SpringApplicationBuilder(WeftDemoApplication.class, ProbeConfiguration.class).run(args.toArray(String[]::new));
    }

    private static String basic(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + user).getBytes(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> call(int port, String method, String path, Object body, String user) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .header("Authorization", basic(user));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode awaitStatus(int port, String runId, String expected, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = call(port, "GET", "/api/runs/" + runId, null, "requester");
            assertThat(response.statusCode()).as("GET run response: %s", response.body()).isEqualTo(200);
            last = JSON.readTree(response.body());
            if (expected.equals(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(40);
        }
        fail("Run " + runId + " did not reach " + expected + " within " + timeout + "; last: " + last);
        return null;
    }

    private static JsonNode step(JsonNode run, String key) {
        for (JsonNode step : run.path("steps")) {
            if (key.equals(step.path("key").asText())) {
                return step;
            }
        }
        return null;
    }

    private static String submitRefundRun(int port, String key, int amount, String fault) throws Exception {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", "ORD-1042");
        input.put("customerName", "Aarav Sharma");
        input.put("amount", amount);
        input.put("message", "The headphones are faulty; please refund.");
        input.put("fault", fault);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/runs"))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .header("Authorization", basic("requester"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("workflow", "refund-triage", "input", input))))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("create run: %s", response.body()).isEqualTo(201);
        return JSON.readTree(response.body()).path("id").asText();
    }

    /* -------------------------------------------------------------------- test */

    @Test
    void twoInstancesShareWorkRecoverALeaseFenceTheStalledWorkerAndApproveAcrossInstances() throws Exception {
        int portA = freePort();
        int portB = freePort();
        ConfigurableApplicationContext instanceA = startInstance("A", portA);
        ConfigurableApplicationContext instanceB = startInstance("B", portB);
        JdbcClient jdbc = instanceA.getBean(JdbcClient.class);
        try {
            String workerA = instanceA.getBean(WorkerLoop.class).workerId();
            String workerB = instanceB.getBean(WorkerLoop.class).workerId();
            assertThat(workerA).isNotEqualTo(workerB);

            /* 1. Blocking tool on attempt 1, lease expiry, takeover by the other instance. */
            HttpResponse<String> created = call(portA, "POST", "/api/runs",
                    Map.of("workflow", "multi-instance-blocking-probe", "input", Map.of("x", 1)), "requester");
            assertThat(created.statusCode()).as("create probe run: %s", created.body()).isEqualTo(201);
            String probeRunId = JSON.readTree(created.body()).path("id").asText();

            assertThat(FIRST_CALL_ENTERED.await(15, TimeUnit.SECONDS))
                    .as("the first tool invocation should have started and blocked").isTrue();
            Map<String, Object> running = jdbc.sql("""
                            SELECT id, step_key, status, attempt, lease_owner
                              FROM step_runs WHERE run_id = ?::uuid AND step_key = 'call'
                            """)
                    .param(probeRunId).query().singleRow();
            assertThat(running.get("status")).isEqualTo("RUNNING");
            assertThat(((Number) running.get("attempt")).intValue()).isEqualTo(1);
            String owner1 = (String) running.get("lease_owner");
            String firstInstance = owner1.equals(workerA) ? "A" : "B";
            String secondInstance = firstInstance.equals("A") ? "B" : "A";
            assertThat(owner1).isIn(workerA, workerB);
            assertThat(running.get("id")).isNotNull();

            // Simulate a stalled worker: force the lease into the past. The blocked worker's
            // heartbeat is effectively disabled for this test, so only a reaper can recover it.
            jdbc.sql("UPDATE step_runs SET lease_expires_at = now() - interval '1 second' WHERE id = ?")
                    .param((UUID) running.get("id")).update();

            JsonNode probeDone = awaitStatus(portA, probeRunId, "SUCCEEDED", Duration.ofSeconds(15));
            assertThat(step(probeDone, "call").path("output").path("call").asText()).isEqualTo("fast-attempt");
            List<Map<String, Object>> attempts = jdbc.sql("""
                            SELECT a.attempt, a.status
                              FROM step_attempts a JOIN step_runs s ON s.id = a.step_run_id
                             WHERE s.run_id = ?::uuid ORDER BY a.attempt
                            """)
                    .param(probeRunId).query().listOfRows();
            assertThat(attempts).extracting(row -> row.get("status")).containsExactly("LEASE_EXPIRED", "SUCCEEDED");

            // The blocked attempt 1 ran on one instance; attempt 2 must have been claimed by the
            // other instance (the first one's only worker permit was still occupied by attempt 1).
            assertThat(INVOCATIONS).containsExactly(firstInstance + ":1", secondInstance + ":2");

            // Release the stalled worker: its late completion for attempt 1 must be fenced out.
            RELEASE_FIRST_CALL.countDown();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            double staleTotal = 0;
            while (System.nanoTime() < deadline) {
                staleTotal = staleTotal(instanceA) + staleTotal(instanceB);
                if (staleTotal >= 1.0) {
                    break;
                }
                Thread.sleep(50);
            }
            assertThat(staleTotal).as("stale completions counter across both instances").isGreaterThanOrEqualTo(1.0);
            Thread.sleep(200);
            JsonNode afterStale = awaitStatus(portA, probeRunId, "SUCCEEDED", Duration.ofSeconds(5));
            assertThat(step(afterStale, "call").path("output").path("call").asText()).isEqualTo("fast-attempt");
            assertThat(jdbc.sql("""
                            SELECT a.status FROM step_attempts a JOIN step_runs s ON s.id = a.step_run_id
                             WHERE s.run_id = ?::uuid ORDER BY a.attempt
                            """).param(probeRunId).query(String.class).list())
                    .containsExactly("LEASE_EXPIRED", "SUCCEEDED");
            assertThat(jdbc.sql("SELECT count(*) FROM step_attempts a JOIN step_runs s ON s.id = a.step_run_id WHERE s.run_id = ?::uuid")
                    .param(probeRunId).query(Long.class).single()).isEqualTo(2L);

            /* 2. Both instances process a batch of runs concurrently with no duplicate refunds. */
            int batch = 12;
            List<String> runIds = new ArrayList<>();
            for (int i = 0; i < batch; i++) {
                int port = i % 2 == 0 ? portA : portB;
                runIds.add(submitRefundRun(port, "multi-batch-" + i, 199, "none"));
            }
            for (int i = 0; i < batch; i++) {
                JsonNode done = awaitStatus(i % 2 == 0 ? portB : portA, runIds.get(i), "SUCCEEDED", Duration.ofSeconds(30));
                assertThat(step(done, "approval").path("status").asText()).isEqualTo("SKIPPED");
                assertThat(step(done, "issue_refund").path("output").path("replayed").asBoolean()).isFalse();
            }
            List<String> refundIds = new ArrayList<>();
            for (String runId : runIds) {
                assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                        .param(runId + ":issue_refund").query(Long.class).single()).isEqualTo(1L);
                refundIds.add(jdbc.sql("SELECT refund_id FROM demo_refunds WHERE idempotency_key = ?")
                        .param(runId + ":issue_refund").query(String.class).single());
            }
            assertThat(refundIds).doesNotHaveDuplicates().hasSize(batch);

            /* 3. A run parked on one instance is decided through the other instance. */
            String approvalRunId = submitRefundRun(portA, "multi-approval-1", 1499, "none");
            JsonNode waiting = awaitStatus(portB, approvalRunId, "WAITING_APPROVAL", Duration.ofSeconds(20));
            String approvalStepId = step(waiting, "approval").path("id").asText();
            assertThat(step(waiting, "approval").path("approvalDecisions")).isEmpty();

            HttpResponse<String> firstVote = call(portB, "POST",
                    "/api/runs/" + approvalRunId + "/steps/" + approvalStepId + "/decision",
                    Map.of("decision", "approve", "comment", "reviewer on instance B"), "reviewer");
            assertThat(firstVote.statusCode()).as("first vote: %s", firstVote.body()).isEqualTo(200);
            assertThat(JSON.readTree(firstVote.body()).path("status").asText()).isEqualTo("WAITING_APPROVAL");

            HttpResponse<String> secondVote = call(portA, "POST",
                    "/api/runs/" + approvalRunId + "/steps/" + approvalStepId + "/decision",
                    Map.of("decision", "approve", "comment", "finance on instance A"), "finance");
            assertThat(secondVote.statusCode()).as("second vote: %s", secondVote.body()).isEqualTo(200);
            assertThat(JSON.readTree(secondVote.body()).path("status").asText()).isEqualTo("RUNNING");

            JsonNode approved = awaitStatus(portA, approvalRunId, "SUCCEEDED", Duration.ofSeconds(15));
            assertThat(step(approved, "approval").path("output").path("approvers")).hasSize(2);
            assertThat(step(approved, "approval").path("approvalDecisions")).hasSize(2);
            assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                    .param(approvalRunId + ":issue_refund").query(Long.class).single()).isEqualTo(1L);
        } finally {
            RELEASE_FIRST_CALL.countDown();
            instanceB.close();
            instanceA.close();
            try (java.sql.Connection connection = java.sql.DriverManager.getConnection(
                    TestEnvironment.POSTGRES.getJdbcUrl(), TestEnvironment.POSTGRES.getUsername(),
                    TestEnvironment.POSTGRES.getPassword());
                 java.sql.Statement statement = connection.createStatement()) {
                statement.execute("DELETE FROM workflows WHERE name = 'multi-instance-blocking-probe'");
            } catch (Exception ignored) {
                // best-effort cleanup of the test-only workflow
            }
        }
    }

    @Test
    void supportAgentToolApprovalParkedOnOneInstanceIsResumedByTheOtherAndRefundsOnce() throws Exception {
        int portA = freePort();
        int portB = freePort();
        ConfigurableApplicationContext instanceA = startInstance("A", portA);
        ConfigurableApplicationContext instanceB = startInstance("B", portB);
        JdbcClient jdbc = instanceA.getBean(JdbcClient.class);
        try {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("orderId", "ORD-2087");
            input.put("customerName", "Meera Iyer");
            input.put("amount", 199);
            input.put("message", "Bought by mistake, please refund.");
            HttpResponse<String> created = call(portA, "POST", "/api/runs",
                    Map.of("workflow", "support-agent", "input", input), "requester");
            assertThat(created.statusCode()).as("create support-agent run: %s", created.body()).isEqualTo(201);
            String runId = JSON.readTree(created.body()).path("id").asText();

            // The worker may park the run on either instance; read it through the other one.
            JsonNode waiting = awaitStatus(portB, runId, "WAITING_APPROVAL", Duration.ofSeconds(20));
            JsonNode resolve = step(waiting, "resolve");
            assertThat(resolve.path("status").asText()).isEqualTo("WAITING_APPROVAL");
            JsonNode agent = resolve.path("agent");
            assertThat(agent.path("status").asText()).isEqualTo("WAITING_TOOL_APPROVAL");
            assertThat(agent.path("turns").asInt()).isEqualTo(2);
            assertThat(agent.path("toolCalls")).hasSize(2);
            JsonNode refundCall = agent.path("toolCalls").get(1);
            assertThat(refundCall.path("tool").asText()).isEqualTo("issue_refund_for_order");
            assertThat(refundCall.path("status").asText()).isEqualTo("AWAITING_APPROVAL");
            String key = runId + ":resolve:" + refundCall.path("toolCallId").asText();
            assertThat(refundCall.path("idempotencyKey").asText()).isEqualTo(key);
            assertThat(refundCall.path("toolCallId").asText()).isEqualTo(agent.path("pendingToolCallId").asText());
            assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                    .param(key).query(Long.class).single()).isZero();
            String stepId = resolve.path("id").asText();

            // First vote on instance B, final vote on instance A; either instance resumes the loop.
            HttpResponse<String> firstVote = call(portB, "POST",
                    "/api/runs/" + runId + "/steps/" + stepId + "/decision",
                    Map.of("decision", "approve", "comment", "reviewer vote on instance B"), "reviewer");
            assertThat(firstVote.statusCode()).as("first vote: %s", firstVote.body()).isEqualTo(200);
            assertThat(JSON.readTree(firstVote.body()).path("status").asText()).isEqualTo("WAITING_APPROVAL");
            assertThat(step(JSON.readTree(firstVote.body()), "resolve").path("agent").path("toolCalls").get(1)
                    .path("decisions")).hasSize(1);
            assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                    .param(key).query(Long.class).single()).isZero();

            HttpResponse<String> secondVote = call(portA, "POST",
                    "/api/runs/" + runId + "/steps/" + stepId + "/decision",
                    Map.of("decision", "approve", "comment", "finance vote on instance A"), "finance");
            assertThat(secondVote.statusCode()).as("second vote: %s", secondVote.body()).isEqualTo(200);
            assertThat(JSON.readTree(secondVote.body()).path("status").asText()).isIn("RUNNING", "SUCCEEDED");

            JsonNode done = awaitStatus(portB, runId, "SUCCEEDED", Duration.ofSeconds(20));
            JsonNode finished = step(done, "resolve");
            JsonNode finishedAgent = finished.path("agent");
            assertThat(finishedAgent.path("status").asText()).isEqualTo("COMPLETED");
            assertThat(finishedAgent.path("stopReason").asText()).isEqualTo("schema_output");
            assertThat(finishedAgent.path("turns").asInt()).isEqualTo(3);
            assertThat(finishedAgent.path("toolCallCount").asInt()).isEqualTo(2);
            assertThat(finishedAgent.path("finalOutput").path("status").asText()).isEqualTo("issued");
            String refundId = finishedAgent.path("finalOutput").path("refundId").asText();
            assertThat(refundId).startsWith("RF-");
            JsonNode finishedRefund = finishedAgent.path("toolCalls").get(1);
            assertThat(finishedRefund.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(finishedRefund.path("approvedBy").asText()).isEqualTo("finance");
            assertThat(finishedRefund.path("decisions")).hasSize(2);
            assertThat(finishedRefund.path("result").path("refundId").asText()).isEqualTo(refundId);
            assertThat(step(done, "reply").path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                    .param(key).query(Long.class).single()).isEqualTo(1L);
            assertThat(jdbc.sql("SELECT refund_id FROM demo_refunds WHERE idempotency_key = ?")
                    .param(key).query(String.class).single()).isEqualTo(refundId);
        } finally {
            instanceB.close();
            instanceA.close();
        }
    }

    @Test
    void runningAgentToolCallIsTakenOverByTheOtherInstanceWithTheSameKeyAndStalledWorkerIsFenced()
            throws Exception {
        int portA = freePort();
        int portB = freePort();
        ConfigurableApplicationContext instanceA = startInstance("A", portA);
        ConfigurableApplicationContext instanceB = startInstance("B", portB);
        try {
            JdbcClient jdbc = instanceA.getBean(JdbcClient.class);
            String workerA = instanceA.getBean(WorkerLoop.class).workerId();
            String workerB = instanceB.getBean(WorkerLoop.class).workerId();

            HttpResponse<String> created = call(portA, "POST", "/api/runs",
                    Map.of("workflow", "multi-instance-agent-probe", "input", Map.of("orderId", "ORD-1")),
                    "requester");
            assertThat(created.statusCode()).as("create agent probe run: %s", created.body()).isEqualTo(201);
            String runId = JSON.readTree(created.body()).path("id").asText();
            String key = runId + ":resolve:probe-call-1";

            // The first worker has persisted the model turn (agent_tool_calls row) and is blocked inside the tool.
            assertThat(AGENT_FIRST_CALL_ENTERED.await(15, TimeUnit.SECONDS))
                    .as("the first agent tool invocation should have started and blocked").isTrue();
            Map<String, Object> running = jdbc.sql("""
                            SELECT id, status, attempt, lease_owner FROM step_runs
                             WHERE run_id = ?::uuid AND step_key = 'resolve'
                            """).param(runId).query().singleRow();
            assertThat(running.get("status")).isEqualTo("RUNNING");
            assertThat(((Number) running.get("attempt")).intValue()).isEqualTo(1);
            String owner1 = (String) running.get("lease_owner");
            assertThat(owner1).isIn(workerA, workerB);
            String firstInstance = owner1.equals(workerA) ? "A" : "B";
            String secondInstance = firstInstance.equals("A") ? "B" : "A";

            UUID stepRunId = (UUID) running.get("id");
            Map<String, Object> agentRow = jdbc.sql("""
                            SELECT status, turn_count, tool_call_count, pending_tool_call_id
                              FROM agent_state WHERE step_run_id = ?
                            """).param(stepRunId).query().singleRow();
            assertThat(agentRow.get("status")).isEqualTo("RUNNING");
            assertThat(((Number) agentRow.get("turn_count")).intValue()).isEqualTo(1);
            assertThat(((Number) agentRow.get("tool_call_count")).intValue()).isEqualTo(1);
            Map<String, Object> callRow = jdbc.sql("""
                            SELECT tool_name, status, idempotency_key FROM agent_tool_calls
                             WHERE step_run_id = ? AND tool_call_id = 'probe-call-1'
                            """).param(stepRunId).query().singleRow();
            assertThat(callRow.get("tool_name")).isEqualTo("blocking_agent_tool");
            assertThat(callRow.get("status")).isEqualTo("RUNNING");
            assertThat(callRow.get("idempotency_key")).isEqualTo(key);

            // Simulate a stalled worker (heartbeat is effectively disabled in these contexts):
            // the other instance's reaper requeues the step and its worker resumes the loop.
            jdbc.sql("UPDATE step_runs SET lease_expires_at = now() - interval '1 second' WHERE id = ?")
                    .param(stepRunId).update();

            JsonNode done = awaitStatus(portA, runId, "SUCCEEDED", Duration.ofSeconds(20));
            JsonNode resolve = step(done, "resolve");
            assertThat(resolve.path("output").asText()).isEqualTo("probe agent complete");
            JsonNode agent = resolve.path("agent");
            assertThat(agent.path("status").asText()).isEqualTo("COMPLETED");
            assertThat(agent.path("turns").asInt()).isEqualTo(2);
            assertThat(agent.path("toolCallCount").asInt()).isEqualTo(1);
            JsonNode call = agent.path("toolCalls").get(0);
            assertThat(call.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(call.path("idempotencyKey").asText()).isEqualTo(key);
            assertThat(call.path("result").path("call").asText()).isEqualTo("fast-attempt");
            String sideEffect = call.path("result").path("sideEffect").asText();
            assertThat(sideEffect).isEqualTo("SE-1");

            List<Map<String, Object>> attempts = jdbc.sql("""
                            SELECT a.attempt, a.status
                              FROM step_attempts a JOIN step_runs s ON s.id = a.step_run_id
                             WHERE s.run_id = ?::uuid ORDER BY a.attempt
                            """).param(runId).query().listOfRows();
            assertThat(attempts).extracting(row -> row.get("status")).containsExactly("LEASE_EXPIRED", "SUCCEEDED");
            // Attempt 1 ran on the first worker and blocked; attempt 2 was claimed by the other instance
            // (the first instance's only permit was still held) and replayed the same persisted key.
            assertThat(AGENT_INVOCATIONS).containsExactly(firstInstance + ":1:" + key, secondInstance + ":2:" + key);
            assertThat(AGENT_LEDGER_WRITES.get()).as("side-effect writes for the idempotency key").isEqualTo(1);
            assertThat(AGENT_LEDGER).containsOnly(Map.entry(key, sideEffect));

            // Release the stalled worker: its late result must be fenced out by the completed step.
            AGENT_RELEASE_FIRST_CALL.countDown();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            double staleTotal = 0;
            while (System.nanoTime() < deadline) {
                staleTotal = staleTotal(instanceA) + staleTotal(instanceB);
                if (staleTotal >= 1.0) {
                    break;
                }
                Thread.sleep(50);
            }
            assertThat(staleTotal).as("stale completions counter across both instances").isGreaterThanOrEqualTo(1.0);
            Thread.sleep(200);
            JsonNode afterStale = awaitStatus(portA, runId, "SUCCEEDED", Duration.ofSeconds(5));
            assertThat(step(afterStale, "resolve").path("output").asText()).isEqualTo("probe agent complete");
            assertThat(step(afterStale, "resolve").path("agent").path("toolCalls").get(0)
                    .path("result").path("call").asText()).isEqualTo("fast-attempt");
            assertThat(AGENT_LEDGER_WRITES.get()).isEqualTo(1);
            assertThat(jdbc.sql("""
                            SELECT a.status FROM step_attempts a JOIN step_runs s ON s.id = a.step_run_id
                             WHERE s.run_id = ?::uuid ORDER BY a.attempt
                            """).param(runId).query(String.class).list())
                    .containsExactly("LEASE_EXPIRED", "SUCCEEDED");
        } finally {
            AGENT_RELEASE_FIRST_CALL.countDown();
            instanceB.close();
            instanceA.close();
            try (java.sql.Connection connection = java.sql.DriverManager.getConnection(
                    TestEnvironment.POSTGRES.getJdbcUrl(), TestEnvironment.POSTGRES.getUsername(),
                    TestEnvironment.POSTGRES.getPassword());
                 java.sql.Statement statement = connection.createStatement()) {
                statement.execute("DELETE FROM workflows WHERE name = 'multi-instance-agent-probe'");
            } catch (Exception ignored) {
                // best-effort cleanup of the test-only workflow
            }
        }
    }

    private static double staleTotal(ConfigurableApplicationContext context) {
        MeterRegistry registry = context.getBean(MeterRegistry.class);
        double total = 0;
        for (Counter counter : registry.find("weft.steps.stale_completions").counters()) {
            total += counter.count();
        }
        return total;
    }
}
