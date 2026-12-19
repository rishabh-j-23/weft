package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.demo.WeftDemoApplication;
import dev.weft.engine.WorkerLoop;
import dev.weft.support.TestEnvironment;
import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    private static double staleTotal(ConfigurableApplicationContext context) {
        MeterRegistry registry = context.getBean(MeterRegistry.class);
        double total = 0;
        for (Counter counter : registry.find("weft.steps.stale_completions").counters()) {
            total += counter.count();
        }
        return total;
    }
}
