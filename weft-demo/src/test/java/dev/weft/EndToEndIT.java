package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import dev.weft.support.AbstractEndToEndIT;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Black-box tests over the real HTTP API with real workers. The only stand-in is
 * the deterministic mock LLM provider, so these tests exercise the same path a
 * reviewer clicking through the dashboard does.
 */
class EndToEndIT extends AbstractEndToEndIT {

    @Autowired
    TestRestTemplate rest;

    /* ------------------------------------------------------------------ helpers */

    private static Map<String, Object> input(String orderId, String customer, int amount, String message, String fault) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", orderId);
        input.put("customerName", customer);
        input.put("amount", amount);
        input.put("message", message);
        input.put("fault", fault);
        return input;
    }

    private static final String REQUESTER = "requester";
    private static final String REVIEWER = "reviewer";
    private static final String FINANCE = "finance";
    private static final String ADMIN = "admin";

    private static HttpHeaders jsonHeaders(String idempotencyKey) {
        return jsonHeadersFor(REQUESTER, idempotencyKey);
    }

    private static HttpHeaders jsonHeadersFor(String user, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBasicAuth(user, user);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }

    private ResponseEntity<JsonNode> getAs(String path, String user) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(jsonHeadersFor(user, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> decideAs(String runId, String stepId, String user, String decision, String comment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("decidedBy", "ignored-when-authenticated");
        body.put("comment", comment);
        return rest.exchange("/api/runs/" + runId + "/steps/" + stepId + "/decision", HttpMethod.POST,
                new HttpEntity<>(body, jsonHeadersFor(user, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> postRun(Map<String, Object> input, String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflow", "refund-triage");
        body.put("input", input);
        return rest.exchange("/api/runs", HttpMethod.POST, new HttpEntity<>(body, jsonHeaders(idempotencyKey)), JsonNode.class);
    }

    private String start(Map<String, Object> input, String idempotencyKey) {
        ResponseEntity<JsonNode> response = postRun(input, idempotencyKey);
        assertThat(response.getStatusCode().value()).as("create run response: %s", response.getBody()).isEqualTo(201);
        assertThat(response.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("false");
        return response.getBody().path("id").asText();
    }

    private JsonNode fetch(String runId) {
        ResponseEntity<JsonNode> response = getAs("/api/runs/" + runId, REQUESTER);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        return response.getBody();
    }

    private JsonNode awaitStatus(String runId, String expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = fetch(runId);
            if (expected.equals(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(40);
        }
        fail("Run " + runId + " did not reach " + expected + " within " + timeout + "; last state: " + last);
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

    private static List<String> keys(JsonNode run) {
        List<String> keys = new ArrayList<>();
        run.path("steps").forEach(step -> keys.add(step.path("key").asText()));
        return keys;
    }

    private static List<String> eventTypes(JsonNode run) {
        List<String> types = new ArrayList<>();
        run.path("events").forEach(event -> types.add(event.path("type").asText()));
        return types;
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.path(field).asText()));
        return values;
    }

    private long refundRows(String runId) {
        return jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                .param(runId + ":issue_refund")
                .query(Long.class)
                .single();
    }

    /* -------------------------------------------------------------------- tests */

    @Test
    void happyPathLowAmountSkipsApprovalAndIssuesExactlyOneRefund() throws Exception {
        String runId = start(input("ORD-2087", "Meera Iyer", 199,
                "I bought the Python course by mistake and have not started it. Please refund.", "none"), "e2e-low-1");

        JsonNode run = awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(15));

        assertThat(step(run, "approval").path("status").asText()).isEqualTo("SKIPPED");
        assertThat(step(run, "approval").path("attempt").asInt()).isZero();

        JsonNode refund = step(run, "issue_refund");
        assertThat(refund.path("type").asText()).isEqualTo("tool");
        assertThat(refund.path("status").asText()).isEqualTo("SUCCEEDED");
        String refundId = refund.path("output").path("refundId").asText();
        assertThat(refundId).startsWith("RF-");
        assertThat(refund.path("output").path("replayed").asBoolean()).isFalse();
        assertThat(refund.path("output").path("amount").decimalValue()).isEqualByComparingTo("199");

        JsonNode reply = step(run, "reply");
        assertThat(reply.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(reply.path("output").asText())
                .contains("Meera Iyer")
                .contains("Python Crash Course")
                .contains(refundId);

        JsonNode triage = step(run, "triage");
        assertThat(triage.path("output").path("risk").asText()).isEqualTo("low");
        assertThat(triage.path("llm").path("model").asText()).startsWith("mock/");
        assertThat(triage.path("llm").path("promptTokens").asInt()).isPositive();
        assertThat(triage.path("llm").path("costMicros").asLong()).isPositive();

        assertThat(eventTypes(run)).contains("run.created", "step.skipped", "run.succeeded");
        assertThat(texts(run.path("events"), "seq")).isNotEmpty();

        Map<String, Object> ledgerRow = jdbc.sql(
                        "SELECT refund_id, order_id, amount FROM demo_refunds WHERE idempotency_key = ?")
                .param(runId + ":issue_refund")
                .query()
                .singleRow();
        assertThat(ledgerRow.get("refund_id")).isEqualTo(refundId);
        assertThat(ledgerRow.get("order_id")).isEqualTo("ORD-2087");
        assertThat((BigDecimal) ledgerRow.get("amount")).isEqualByComparingTo("199.00");
        assertThat(refundRows(runId)).isEqualTo(1);
    }

    @Test
    void transientCrmFaultIsRetriedWithBackoffThenHumanApprovalResumesTheRun() throws Exception {
        String runId = start(input("ORD-1042", "Aarav Sharma", 1499,
                "The headphones I received have a crackling sound in the left ear. I would like a refund.", "transient"),
                "e2e-fault-1");

        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(20));

        // The CRM lookup is now a Java @AgentTool step rather than a declarative http step.
        JsonNode lookup = step(waiting, "lookup_order");
        assertThat(lookup.path("type").asText()).isEqualTo("tool");
        assertThat(lookup.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(lookup.path("attempt").asInt()).isEqualTo(3);
        assertThat(texts(lookup.path("attempts"), "status")).containsExactly("FAILED", "FAILED", "SUCCEEDED");
        assertThat(lookup.path("attempts").get(0).path("error").asText()).contains("503").contains("Simulated CRM timeout");
        assertThat(lookup.path("output").path("item").asText()).isEqualTo("Noise-cancelling headphones");

        long retryEvents = StreamSupport.stream(waiting.path("events").spliterator(), false)
                .filter(e -> e.path("type").asText().equals("step.retry_scheduled"))
                .filter(e -> e.path("payload").path("step").asText().equals("lookup_order"))
                .filter(e -> e.path("payload").path("delayMs").asLong() > 0)
                .count();
        assertThat(retryEvents).isEqualTo(2);

        // The run is parked before any irreversible side effect.
        JsonNode approval = step(waiting, "approval");
        assertThat(approval.path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(approval.path("approvalPrompt").asText())
                .contains("INR 1499")
                .contains("ORD-1042")
                .contains("Noise-cancelling headphones");
        assertThat(step(waiting, "issue_refund")).isNull();
        assertThat(refundRows(runId)).isZero();

        String approvalStepId = approval.path("id").asText();
        assertThat(approval.path("approvalDecisions")).isEmpty();

        // The requester lacks an approver role and is refused (the principal comes from Basic auth).
        ResponseEntity<JsonNode> forbidden = decideAs(runId, approvalStepId, REQUESTER, "approve", "Self-approval attempt");
        assertThat(forbidden.getStatusCode().value()).isEqualTo(403);
        assertThat(forbidden.getBody().path("error").path("code").asText()).isEqualTo("ROLE_REQUIRED");
        assertThat(refundRows(runId)).isZero();

        // First approver (REVIEWER): vote recorded, run stays parked for the second approver.
        ResponseEntity<JsonNode> first = decideAs(runId, approvalStepId, REVIEWER, "approve",
                "Order verified, approving refund");
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getBody().path("status").asText()).isEqualTo("WAITING_APPROVAL");
        JsonNode afterFirst = step(first.getBody(), "approval");
        assertThat(afterFirst.path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(afterFirst.path("approvedBy").asText()).isEmpty();
        assertThat(afterFirst.path("approvalDecisions")).hasSize(1);
        assertThat(afterFirst.path("approvalDecisions").get(0).path("subject").asText()).isEqualTo(REVIEWER);
        assertThat(afterFirst.path("attempts").get(0).path("status").asText()).isEqualTo("WAITING");
        assertThat(eventTypes(first.getBody())).contains("approval.vote_recorded").doesNotContain("approval.approved");
        assertThat(refundRows(runId)).isZero();

        // Second distinct approver (FINANCE): quorum of 2 satisfied, run resumes.
        ResponseEntity<JsonNode> second = decideAs(runId, approvalStepId, FINANCE, "approve",
                "Budget checked, approving refund");
        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(second.getBody().path("status").asText()).isEqualTo("RUNNING");

        JsonNode done = awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(15));
        assertThat(done.path("createdBy").asText()).isEqualTo(REQUESTER);
        JsonNode approvalDone = step(done, "approval");
        assertThat(approvalDone.path("approvedBy").asText()).isEqualTo(FINANCE);
        assertThat(approvalDone.path("output").path("approved").asBoolean()).isTrue();
        assertThat(approvalDone.path("output").path("decidedBy").asText()).isEqualTo(FINANCE);
        assertThat(approvalDone.path("output").path("requiredApprovals").asInt()).isEqualTo(2);
        assertThat(approvalDone.path("output").path("approvers")).hasSize(2);
        assertThat(approvalDone.path("output").path("approvers").get(0).asText()).isEqualTo(REVIEWER);
        assertThat(approvalDone.path("output").path("approvers").get(1).asText()).isEqualTo(FINANCE);
        assertThat(texts(approvalDone.path("approvalDecisions"), "subject")).containsExactly(REVIEWER, FINANCE);
        assertThat(approvalDone.path("attempts").get(0).path("status").asText()).isEqualTo("APPROVED");

        String refundId = step(done, "issue_refund").path("output").path("refundId").asText();
        assertThat(refundId).startsWith("RF-");
        assertThat(step(done, "issue_refund").path("output").path("replayed").asBoolean()).isFalse();
        assertThat(step(done, "reply").path("output").asText()).contains("Aarav Sharma").contains(refundId);
        assertThat(eventTypes(done)).contains("step.retry_scheduled", "approval.requested", "approval.vote_recorded",
                "approval.approved", "run.succeeded");
        assertThat(refundRows(runId)).isEqualTo(1);

        // The quorum is complete: any further decision is rejected.
        ResponseEntity<JsonNode> duplicate = decideAs(runId, approvalStepId, FINANCE, "approve", null);
        assertThat(duplicate.getStatusCode().value()).isEqualTo(409);
        assertThat(duplicate.getBody().path("error").path("code").asText()).isEqualTo("APPROVAL_NOT_PENDING");
        assertThat(refundRows(runId)).isEqualTo(1);
    }

    @Test
    void highRiskLanguageForcesApprovalEvenForSmallAmountsAndRejectHasNoSideEffect() throws Exception {
        String runId = start(input("ORD-2087", "Meera Iyer", 199,
                "Refund me now or I will contact my lawyer and post about this on social media.", "none"), "e2e-risk-1");

        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(15));
        assertThat(step(waiting, "triage").path("output").path("risk").asText()).isEqualTo("high");
        JsonNode approval = step(waiting, "approval");
        assertThat(approval.path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(approval.path("approvalPrompt").asText()).contains("Escalation language requires a human reviewer");

        String approvalStepId = approval.path("id").asText();
        ResponseEntity<JsonNode> decision = decideAs(runId, approvalStepId, REVIEWER, "reject",
                "Escalated request; handled by support lead");
        assertThat(decision.getStatusCode().value()).isEqualTo(200);

        JsonNode failed = decision.getBody();
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.path("error").asText())
                .contains("Approval rejected by reviewer")
                .contains("Escalated request; handled by support lead");
        assertThat(keys(failed)).containsExactly("triage", "lookup_order", "approval");
        assertThat(step(failed, "approval").path("status").asText()).isEqualTo("FAILED");
        assertThat(eventTypes(failed)).contains("approval.rejected", "run.failed");
        assertThat(refundRows(runId)).isZero();
    }

    @Test
    void idempotentResubmissionReturnsTheOriginalRun() throws Exception {
        Map<String, Object> input = input("ORD-4004", "Sneha Kapoor", 899,
                "The keyboard switches are not what I ordered. I am requesting a refund.", "none");
        ResponseEntity<JsonNode> first = postRun(input, "e2e-idem-1");
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        String runId = first.getBody().path("id").asText();
        awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(15));

        ResponseEntity<JsonNode> second = postRun(input, "e2e-idem-1");
        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(second.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(second.getBody().path("id").asText()).isEqualTo(runId);

        Map<String, Object> changed = input("ORD-4004", "Sneha Kapoor", 1,
                "Different amount with the same key.", "none");
        ResponseEntity<JsonNode> conflict = postRun(changed, "e2e-idem-1");
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().path("error").path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(jdbc.sql("SELECT count(*) FROM runs WHERE idempotency_key = 'e2e-idem-1'").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void concurrentRunsAreAllProcessedWithDistinctRefunds() throws Exception {
        int count = 12;
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                final int index = i;
                Callable<ResponseEntity<JsonNode>> task = () -> {
                    go.await();
                    return postRun(input("ORD-2087", "Meera Iyer", 199, "Concurrent refund request #" + index, "none"),
                            "e2e-concurrent-" + index);
                };
                futures.add(pool.submit(task));
            }
            go.countDown();

            List<String> runIds = new ArrayList<>();
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> response = future.get(20, TimeUnit.SECONDS);
                assertThat(response.getStatusCode().value()).isEqualTo(201);
                runIds.add(response.getBody().path("id").asText());
            }
            assertThat(runIds).doesNotHaveDuplicates().hasSize(count);

            Set<String> refundIds = new HashSet<>();
            for (String runId : runIds) {
                JsonNode run = awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(30));
                assertThat(step(run, "approval").path("status").asText()).isEqualTo("SKIPPED");
                JsonNode refund = step(run, "issue_refund");
                assertThat(refund.path("output").path("replayed").asBoolean()).isFalse();
                refundIds.add(refund.path("output").path("refundId").asText());
                assertThat(refundRows(runId)).isEqualTo(1);
            }
            assertThat(refundIds).hasSize(count);
            assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds").query(Long.class).single()).isEqualTo(count);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void apiErrorsAreStructuredAndCorrelatedWithRequestIds() {
        HttpHeaders json = jsonHeaders(null);

        ResponseEntity<JsonNode> missingWorkflow = rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(Map.of("workflow", "no-such-workflow", "input", Map.of()), json), JsonNode.class);
        assertThat(missingWorkflow.getStatusCode().value()).isEqualTo(404);
        assertThat(missingWorkflow.getBody().path("error").path("code").asText()).isEqualTo("WORKFLOW_NOT_FOUND");
        String requestId = missingWorkflow.getBody().path("requestId").asText();
        assertThat(requestId).isNotBlank();
        assertThat(missingWorkflow.getHeaders().getFirst("X-Request-Id")).isEqualTo(requestId);
        assertThat(missingWorkflow.getBody().path("timestamp").asText()).isNotBlank();

        HttpHeaders withRequestId = jsonHeaders(null);
        withRequestId.set("X-Request-Id", "review-123");
        ResponseEntity<JsonNode> echoed = rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(Map.of("workflow", "no-such-workflow"), withRequestId), JsonNode.class);
        assertThat(echoed.getBody().path("requestId").asText()).isEqualTo("review-123");
        assertThat(echoed.getHeaders().getFirst("X-Request-Id")).isEqualTo("review-123");

        ResponseEntity<JsonNode> validation = rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(Map.of("input", Map.of()), json), JsonNode.class);
        assertThat(validation.getStatusCode().value()).isEqualTo(400);
        assertThat(validation.getBody().path("error").path("code").asText()).isEqualTo("VALIDATION_FAILED");

        ResponseEntity<JsonNode> missingRun = getAs("/api/runs/" + UUID.randomUUID(), REQUESTER);
        assertThat(missingRun.getStatusCode().value()).isEqualTo(404);
        assertThat(missingRun.getBody().path("error").path("code").asText()).isEqualTo("RUN_NOT_FOUND");

        ResponseEntity<JsonNode> malformed = getAs("/api/runs/not-a-uuid", REQUESTER);
        assertThat(malformed.getStatusCode().value()).isEqualTo(400);
        assertThat(malformed.getBody().path("error").path("code").asText()).isEqualTo("MALFORMED_REQUEST");

        Map<String, Object> badWorkflow = Map.of(
                "name", "bad-flow", "description", "typo in a field", "steps",
                List.of(Map.of("key", "a", "type", "http", "htp", Map.of("url", "http://example.com"))));
        ResponseEntity<JsonNode> invalid = rest.exchange("/api/workflows", HttpMethod.POST,
                new HttpEntity<>(badWorkflow, jsonHeadersFor(ADMIN, null)), JsonNode.class);
        assertThat(invalid.getStatusCode().value()).isEqualTo(400);
        assertThat(invalid.getBody().path("error").path("code").asText()).isEqualTo("INVALID_WORKFLOW");
        assertThat(invalid.getBody().path("error").path("message").asText()).contains("htp");

        // A tool step may only reference a handler registered in this application.
        Map<String, Object> unknownTool = Map.of(
                "name", "ghost-flow", "description", "references a tool that does not exist", "steps",
                List.of(Map.of("key", "call", "type", "tool", "tool", Map.of("name", "ghost_handler"))));
        ResponseEntity<JsonNode> unknownToolResponse = rest.exchange("/api/workflows", HttpMethod.POST,
                new HttpEntity<>(unknownTool, jsonHeadersFor(ADMIN, null)), JsonNode.class);
        assertThat(unknownToolResponse.getStatusCode().value()).isEqualTo(400);
        assertThat(unknownToolResponse.getBody().path("error").path("code").asText()).isEqualTo("INVALID_WORKFLOW");
        assertThat(unknownToolResponse.getBody().path("error").path("message").asText())
                .contains("unknown tool 'ghost_handler'")
                .contains("lookup_order");
    }

    @Test
    void metricsHealthDashboardAndStatsAreServed() throws Exception {
        String runId = start(input("ORD-2087", "Meera Iyer", 199, "Please refund the course fee.", "none"), "e2e-obs-1");
        awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(15));

        // The demo API is behind Spring Security: run/metadata reads need a principal,
        // actuator metrics need ADMIN, health and static assets are public.
        ResponseEntity<String> metrics = rest.exchange("/actuator/prometheus", HttpMethod.GET,
                new HttpEntity<>(jsonHeadersFor(ADMIN, null)), String.class);
        assertThat(metrics.getStatusCode().value()).isEqualTo(200);
        assertThat(metrics.getBody())
                .contains("weft_runs_submitted_total{")
                .contains("weft_runs_finished_total{")
                .contains("weft_step_duration_seconds_bucket{")
                .contains("weft_approvals_pending")
                .contains("weft_steps_attempts_total{")
                .contains("weft_steps_skipped_total{")
                .contains("weft_llm_tokens_total{")
                .contains("weft_llm_cost_micros_total{")
                // Spring AOP around @AgentTool methods records these on top of the engine counters.
                .contains("weft_tool_invocations_total{")
                .contains("weft_tool_duration_seconds_bucket{")
                .contains("tool=\"lookup_order\"")
                .contains("tool=\"issue_refund\"")
                .contains("outcome=\"success\"");

        ResponseEntity<String> health = rest.getForEntity("/actuator/health", String.class);
        assertThat(health.getStatusCode().value()).isEqualTo(200);
        assertThat(health.getBody()).contains("\"status\":\"UP\"");

        ResponseEntity<String> index = rest.getForEntity("/", String.class);
        assertThat(index.getStatusCode().value()).isEqualTo(200);
        assertThat(index.getBody()).contains("weft").contains("/app.js").contains("Launch a run");

        ResponseEntity<JsonNode> stats = getAs("/api/stats", REQUESTER);
        assertThat(stats.getStatusCode().value()).isEqualTo(200);
        assertThat(stats.getBody().path("runsTotal").asLong()).isEqualTo(1);
        assertThat(stats.getBody().path("runsByStatus").path("SUCCEEDED").asLong()).isEqualTo(1);
        assertThat(stats.getBody().path("refundsInLedger").asLong()).isEqualTo(1);
        assertThat(stats.getBody().path("llmPromptTokens").asLong()).isPositive();

        ResponseEntity<JsonNode> list = getAs("/api/runs?status=SUCCEEDED&limit=10", REQUESTER);
        assertThat(list.getStatusCode().value()).isEqualTo(200);
        assertThat(list.getBody()).hasSize(1);
        assertThat(list.getBody().get(0).path("id").asText()).isEqualTo(runId);
        assertThat(list.getBody().get(0).path("currentStepKey").asText()).isEqualTo("reply");

        // Both workflows are Java DSL beans registered by the starter's WorkflowRegistrar.
        ResponseEntity<JsonNode> workflows = getAs("/api/workflows", REQUESTER);
        assertThat(workflows.getStatusCode().value()).isEqualTo(200);
        assertThat(texts(workflows.getBody(), "name")).contains("refund-triage", "crash-probe");
        JsonNode refundTriage = getAs("/api/workflows/refund-triage", REQUESTER).getBody();
        assertThat(texts(refundTriage.path("steps"), "type"))
                .containsExactly("llm", "tool", "approval", "tool", "llm");
        JsonNode policy = refundTriage.path("steps").get(2).path("approval");
        assertThat(policy.path("approverRoles")).hasSize(2);
        assertThat(policy.path("approverRoles").get(0).asText()).isEqualTo("REVIEWER");
        assertThat(policy.path("requiredApprovals").asInt()).isEqualTo(2);
        assertThat(policy.path("separationOfDuties").asBoolean()).isTrue();
    }
}
