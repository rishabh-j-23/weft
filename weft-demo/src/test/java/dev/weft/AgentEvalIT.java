package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.support.AbstractEndToEndIT;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Deterministic 30-scenario evaluation of the durable {@code support-agent} workflow over
 * the real HTTP stack, PostgreSQL, and demo CRM/refund services with the offline mock
 * tool-calling model.
 *
 * <p>Every scenario is one full run: submit as {@code requester}, wait for the agent loop
 * to either park for a tool-call approval or finish, cast real reviewer/finance votes over
 * the decision endpoint when required, then assert the outcome, the agent timeline, the
 * tool-call states and the refund ledger. The suite writes a machine-readable summary to
 * {@code weft-demo/target/agent-eval-results.json} (copied to
 * {@code loadtest/results/agent-eval.json} for docs/BENCHMARKS.md).
 */
class AgentEvalIT extends AbstractEndToEndIT {

    private static final String REQUESTER = "requester";
    private static final String REVIEWER = "reviewer";
    private static final String FINANCE = "finance";

    private record Scenario(String id, String kind, String orderId, String customer, int amount, String message,
                            String action, String comment, String expectedOutcome, boolean expectApproval,
                            int expectedRefunds) {
    }

    private record Result(Scenario scenario, String runId, String status, String outcome, String refundId,
                          boolean sawApproval, int turns, int toolCalls, long promptTokens, long completionTokens,
                          long costMicros, long durationMs, String refundToolStatus, String refundToolError) {
    }

    @Autowired
    TestRestTemplate rest;

    private final ObjectMapper mapper = new ObjectMapper();

    private static Map<String, String> customers() {
        Map<String, String> customers = new LinkedHashMap<>();
        customers.put("ORD-1042", "Aarav Sharma");
        customers.put("ORD-2087", "Meera Iyer");
        customers.put("ORD-3150", "Rohan Verma");
        customers.put("ORD-4004", "Sneha Kapoor");
        return customers;
    }

    private static List<Scenario> scenarios() {
        List<Scenario> scenarios = new ArrayList<>();
        Map<String, String> customers = customers();
        int n = 0;

        // 12 happy-path runs: valid order/amount, approved by two distinct human approvers.
        Object[][] issued = {
                {"ORD-1042", 1499, "Headphones arrived cracked."},
                {"ORD-1042", 750, "Partial refund for a missing cable."},
                {"ORD-1042", 1499, "Changed my mind, please refund."},
                {"ORD-2087", 199, "Bought by mistake."},
                {"ORD-2087", 100, "Partial refund for a damaged cover."},
                {"ORD-2087", 199, "Duplicate order."},
                {"ORD-3150", 5999, "Smartwatch never arrived."},
                {"ORD-3150", 3000, "Partial refund after a delayed delivery."},
                {"ORD-3150", 5999, "Defective display."},
                {"ORD-4004", 899, "Keyboard missing keys."},
                {"ORD-4004", 450, "Partial refund for a missing cable."},
                {"ORD-4004", 899, "Wrong switch type delivered."},
        };
        for (Object[] row : issued) {
            String orderId = (String) row[0];
            scenarios.add(new Scenario(String.format("E%02d", ++n), "issued", orderId, customers.get(orderId),
                    (Integer) row[1], (String) row[2], "approve", "", "issued", true, 1));
        }

        // 6 runs where a reviewer rejects the refund tool call; denial is fed back to the model.
        Object[][] denied = {
                {"ORD-1042", 1499, "Headphones crackle.", "Outside the refund window"},
                {"ORD-2087", 199, "Bought by mistake.", "Digital goods are non-refundable"},
                {"ORD-3150", 5999, "Never arrived.", "Delivery investigation still open"},
                {"ORD-4004", 899, "Missing keys.", "Replacement already shipped"},
                {"ORD-1042", 300, "Partial refund.", "Requested amount not verified"},
                {"ORD-3150", 1200, "Partial refund.", "Escalated to fraud review"},
        };
        for (Object[] row : denied) {
            String orderId = (String) row[0];
            scenarios.add(new Scenario(String.format("E%02d", ++n), "denied", orderId, customers.get(orderId),
                    (Integer) row[1], (String) row[2], "reject", (String) row[3], "blocked", true, 0));
        }

        // 4 runs where the approved tool call is rejected by the refund service (amount > order amount).
        Object[][] overAmount = {
                {"ORD-2087", 500, "Bought by mistake."},
                {"ORD-1042", 5000, "Headphones crackle."},
                {"ORD-4004", 1200, "Missing keys."},
                {"ORD-3150", 7000, "Never arrived."},
        };
        for (Object[] row : overAmount) {
            String orderId = (String) row[0];
            scenarios.add(new Scenario(String.format("E%02d", ++n), "over_amount", orderId, customers.get(orderId),
                    (Integer) row[1], (String) row[2], "approve", "", "blocked", true, 0));
        }

        // 3 runs where the model's refund arguments fail JSON-Schema validation (minimum 0.01) before parking.
        for (String orderId : List.of("ORD-1042", "ORD-2087", "ORD-4004")) {
            scenarios.add(new Scenario(String.format("E%02d", ++n), "invalid_amount", orderId, customers.get(orderId),
                    0, "No amount given.", "none", "", "blocked", false, 0));
        }

        // 5 runs where the lookup tool fails (unknown order); the tool error is fed back to the model.
        String[] unknownOrders = {"ORD-9991", "ORD-0000", "ORD-7777", "ORD-5555", "ORD-1234"};
        String[] unknownMessages = {"Where is my refund?", "Never delivered.", "Wrong item.",
                "Damaged on arrival.", "Missing from the parcel."};
        for (int i = 0; i < unknownOrders.length; i++) {
            scenarios.add(new Scenario(String.format("E%02d", ++n), "unknown_order", unknownOrders[i], "Test Customer",
                    100 + i * 50, unknownMessages[i], "none", "", "not_issued", false, 0));
        }
        return scenarios;
    }

    private static HttpHeaders headers(String user, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBasicAuth(user, user);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }

    private ResponseEntity<JsonNode> submit(Scenario scenario) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", scenario.orderId());
        input.put("customerName", scenario.customer());
        input.put("amount", scenario.amount());
        input.put("message", scenario.message());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflow", "support-agent");
        body.put("input", input);
        return rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(body, headers(REQUESTER, "agent-eval-" + scenario.id() + "-" + UUID.randomUUID())),
                JsonNode.class);
    }

    private JsonNode getRun(String runId) {
        ResponseEntity<JsonNode> response = rest.exchange("/api/runs/" + runId, HttpMethod.GET,
                new HttpEntity<>(headers(REQUESTER, null)), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }

    private ResponseEntity<JsonNode> decide(String runId, String stepId, String user, String decision, String comment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("comment", comment);
        return rest.exchange("/api/runs/" + runId + "/steps/" + stepId + "/decision", HttpMethod.POST,
                new HttpEntity<>(body, headers(user, null)), JsonNode.class);
    }

    private JsonNode awaitRun(String runId, java.util.Set<String> statuses, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = getRun(runId);
            if (statuses.contains(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(30);
        }
        fail("Run " + runId + " did not reach " + statuses + " within " + timeout + "; last state: " + last);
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

    private static JsonNode toolCall(JsonNode resolve, String tool) {
        for (JsonNode call : resolve.path("agent").path("toolCalls")) {
            if (tool.equals(call.path("tool").asText())) {
                return call;
            }
        }
        return null;
    }

    private long refundCount() {
        Long count = jdbc.sql("SELECT count(*) FROM demo_refunds").query(Long.class).single();
        return count == null ? 0L : count;
    }

    @Test
    void thirtyScenarioSupportAgentEvaluation() throws Exception {
        List<Scenario> scenarios = scenarios();
        assertThat(scenarios).hasSize(30);
        List<Result> results = new ArrayList<>();
        long startedSuite = System.nanoTime();
        int expectedLedger = 0;

        for (Scenario scenario : scenarios) {
            long started = System.nanoTime();
            ResponseEntity<JsonNode> created = submit(scenario);
            assertThat(created.getStatusCode().value()).as("submit " + scenario.id()).isEqualTo(201);
            String runId = created.getBody().path("id").asText();

            JsonNode run = awaitRun(runId, java.util.Set.of("WAITING_APPROVAL", "SUCCEEDED", "FAILED"),
                    Duration.ofSeconds(20));
            boolean sawApproval = false;
            if ("WAITING_APPROVAL".equals(run.path("status").asText())) {
                sawApproval = true;
                JsonNode resolve = step(run, "resolve");
                assertThat(resolve.path("status").asText()).isEqualTo("WAITING_APPROVAL");
                assertThat(resolve.path("agent").path("pendingToolCallId").asText()).isNotBlank();
                String stepId = resolve.path("id").asText();
                if ("reject".equals(scenario.action())) {
                    ResponseEntity<JsonNode> rejected = decide(runId, stepId, REVIEWER, "reject", scenario.comment());
                    assertThat(rejected.getStatusCode().value()).as("reject " + scenario.id()).isEqualTo(200);
                } else if ("approve".equals(scenario.action())) {
                    ResponseEntity<JsonNode> first = decide(runId, stepId, REVIEWER, "approve", "eval reviewer");
                    assertThat(first.getStatusCode().value()).isEqualTo(200);
                    assertThat(first.getBody().path("status").asText()).isEqualTo("WAITING_APPROVAL");
                    ResponseEntity<JsonNode> second = decide(runId, stepId, FINANCE, "approve", "eval finance");
                    assertThat(second.getStatusCode().value()).isEqualTo(200);
                } else {
                    fail("Scenario " + scenario.id() + " parked for approval but action was " + scenario.action());
                }
            }
            assertThat(sawApproval).as("approval parking for " + scenario.id()).isEqualTo(scenario.expectApproval());

            JsonNode finished = awaitRun(runId, java.util.Set.of("SUCCEEDED", "FAILED"), Duration.ofSeconds(20));
            JsonNode resolve = step(finished, "resolve");
            JsonNode agent = resolve.path("agent");
            JsonNode output = agent.path("finalOutput");
            String outcome = output.path("status").asText();
            String refundId = output.path("refundId").asText();
            JsonNode refundCall = toolCall(resolve, "issue_refund_for_order");
            String refundToolStatus = refundCall == null ? "" : refundCall.path("status").asText();
            String refundToolError = refundCall == null ? "" : refundCall.path("error").asText("");

            assertThat(finished.path("status").asText()).as("run status " + scenario.id()).isEqualTo("SUCCEEDED");
            assertThat(resolve.path("status").asText()).as("resolve status " + scenario.id()).isEqualTo("SUCCEEDED");
            assertThat(agent.path("status").asText()).as("agent status " + scenario.id()).isEqualTo("COMPLETED");
            assertThat(agent.path("stopReason").asText()).as("stop reason " + scenario.id()).isEqualTo("schema_output");
            assertThat(output.path("refundId").isTextual()).as("schema refundId " + scenario.id()).isTrue();
            assertThat(output.path("status").isTextual()).as("schema status " + scenario.id()).isTrue();
            assertThat(output.path("summary").asText()).as("schema summary " + scenario.id()).isNotBlank();
            assertThat(outcome).as("outcome " + scenario.id()).isEqualTo(scenario.expectedOutcome());
            assertThat(step(finished, "reply").path("status").asText()).as("reply " + scenario.id())
                    .isEqualTo("SUCCEEDED");

            expectedLedger += scenario.expectedRefunds();
            assertThat(refundCount()).as("refund ledger after " + scenario.id()).isEqualTo(expectedLedger);

            switch (scenario.kind()) {
                case "issued" -> {
                    assertThat(refundId).as("refundId " + scenario.id()).startsWith("RF-");
                    assertThat(refundToolStatus).isEqualTo("SUCCEEDED");
                    assertThat(refundCall.path("result").path("refundId").asText()).isEqualTo(refundId);
                    assertThat(agent.path("turns").asInt()).isEqualTo(3);
                    assertThat(agent.path("toolCallCount").asInt()).isEqualTo(2);
                    assertThat(refundCall.path("decisions")).hasSize(2);
                }
                case "denied" -> {
                    assertThat(refundId).isEmpty();
                    assertThat(outcome).isEqualTo("blocked");
                    assertThat(refundToolStatus).isEqualTo("DENIED");
                    assertThat(output.path("summary").asText()).contains("denied by reviewer");
                    assertThat(agent.path("turns").asInt()).isEqualTo(3);
                    assertThat(refundCall.path("decisions").get(0).path("decision").asText()).isEqualTo("reject");
                }
                case "over_amount" -> {
                    assertThat(refundId).isEmpty();
                    assertThat(outcome).isEqualTo("blocked");
                    assertThat(refundToolStatus).isEqualTo("FAILED");
                    assertThat(refundToolError).contains("HTTP 422");
                    assertThat(output.path("summary").asText()).contains("HTTP 422");
                    assertThat(agent.path("turns").asInt()).isEqualTo(3);
                }
                case "invalid_amount" -> {
                    assertThat(refundId).isEmpty();
                    assertThat(outcome).isEqualTo("blocked");
                    assertThat(refundToolStatus).isEqualTo("FAILED");
                    assertThat(refundToolError).contains("Invalid arguments for tool 'issue_refund_for_order'")
                            .contains("must be >= 0.01");
                    assertThat(output.path("summary").asText()).contains("Invalid arguments");
                    assertThat(agent.path("turns").asInt()).isEqualTo(3);
                }
                case "unknown_order" -> {
                    assertThat(outcome).isEqualTo("not_issued");
                    assertThat(refundCall).isNull();
                    assertThat(agent.path("turns").asInt()).isEqualTo(2);
                    assertThat(agent.path("toolCallCount").asInt()).isEqualTo(1);
                    JsonNode lookup = toolCall(resolve, "get_order");
                    assertThat(lookup.path("status").asText()).isEqualTo("FAILED");
                    assertThat(lookup.path("error").asText()).contains("HTTP 404");
                    assertThat(output.path("summary").asText()).contains(scenario.orderId());
                }
                default -> fail("Unknown scenario kind " + scenario.kind());
            }

            results.add(new Result(scenario, runId, finished.path("status").asText(), outcome, refundId, sawApproval,
                    agent.path("turns").asInt(), agent.path("toolCallCount").asInt(),
                    agent.path("promptTokens").asLong(), agent.path("completionTokens").asLong(),
                    agent.path("costMicros").asLong(), (System.nanoTime() - started) / 1_000_000L,
                    refundToolStatus, refundToolError));
        }

        long suiteDurationMs = (System.nanoTime() - startedSuite) / 1_000_000L;
        Map<String, Long> byOutcome = new LinkedHashMap<>();
        for (Result result : results) {
            byOutcome.merge(result.outcome(), 1L, Long::sum);
        }
        assertThat(byOutcome).containsEntry("issued", 12L).containsEntry("blocked", 13L).containsEntry("not_issued", 5L);
        assertThat(expectedLedger).isEqualTo(12);
        assertThat(refundCount()).isEqualTo(12);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("generatedAt", Instant.now().toString());
        summary.put("workflow", "support-agent");
        summary.put("model", "mock deterministic (MockAgentModel/MockLlmProvider)");
        summary.put("scenarios", results.size());
        summary.put("runStatusSucceeded", results.size());
        summary.put("byOutcome", byOutcome);
        summary.put("refundsInLedger", expectedLedger);
        summary.put("suiteDurationMs", suiteDurationMs);
        summary.put("totalTurns", results.stream().mapToInt(Result::turns).sum());
        summary.put("totalToolCalls", results.stream().mapToInt(Result::toolCalls).sum());
        summary.put("promptTokens", results.stream().mapToLong(Result::promptTokens).sum());
        summary.put("completionTokens", results.stream().mapToLong(Result::completionTokens).sum());
        summary.put("costMicros", results.stream().mapToLong(Result::costMicros).sum());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Result result : results) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", result.scenario().id());
            row.put("kind", result.scenario().kind());
            row.put("orderId", result.scenario().orderId());
            row.put("amount", result.scenario().amount());
            row.put("outcome", result.outcome());
            row.put("refundId", result.refundId());
            row.put("approvalParked", result.sawApproval());
            row.put("turns", result.turns());
            row.put("toolCalls", result.toolCalls());
            row.put("promptTokens", result.promptTokens());
            row.put("completionTokens", result.completionTokens());
            row.put("costMicros", result.costMicros());
            row.put("durationMs", result.durationMs());
            row.put("refundToolStatus", result.refundToolStatus());
            row.put("runId", result.runId());
            rows.add(row);
        }
        summary.put("results", rows);

        Path out = Path.of("target", "agent-eval-results.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(summary) + "\n");
        System.out.printf(Locale.ROOT, "AGENT EVAL: %d/%d scenarios, outcomes=%s, refunds=%d, turns=%d, toolCalls=%d, suite=%dms -> %s%n",
                results.size(), scenarios.size(), byOutcome, expectedLedger, summary.get("totalTurns"),
                summary.get("totalToolCalls"), suiteDurationMs, out.toAbsolutePath());
    }
}
