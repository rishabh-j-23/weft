package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import dev.weft.support.AbstractEndToEndIT;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
 * End-to-end manual retry of a failed step ({@code POST /api/runs/{id}/retry}):
 * admin-only gate, fresh attempt budget without resetting the fencing token,
 * continuation after recovery, and a fresh approval round for rejected approvals.
 */
class ManualRetryIT extends AbstractEndToEndIT {

    private static final String REQUESTER = "requester";
    private static final String REVIEWER = "reviewer";
    private static final String FINANCE = "finance";
    private static final String ADMIN = "admin";

    @Autowired
    TestRestTemplate rest;

    private static HttpHeaders headers(String user, String password, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (user != null) {
            headers.setBasicAuth(user, password);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }

    private ResponseEntity<JsonNode> registerWorkflow(Map<String, Object> definition) {
        return rest.exchange("/api/workflows", HttpMethod.POST,
                new HttpEntity<>(definition, headers(ADMIN, ADMIN, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> submitRun(String workflow, Map<String, Object> input, String key) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflow", workflow);
        body.put("input", input);
        return rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(body, headers(REQUESTER, REQUESTER, key)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getRun(String runId) {
        return rest.exchange("/api/runs/" + runId, HttpMethod.GET,
                new HttpEntity<>(headers(REQUESTER, REQUESTER, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> retry(String runId, String user, String password) {
        return rest.exchange("/api/runs/" + runId + "/retry", HttpMethod.POST,
                new HttpEntity<>(headers(user, password, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> decide(String runId, String stepId, String user, String decision, String comment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("comment", comment);
        return rest.exchange("/api/runs/" + runId + "/steps/" + stepId + "/decision", HttpMethod.POST,
                new HttpEntity<>(body, headers(user, user, null)), JsonNode.class);
    }

    private ResponseEntity<String> prometheus() {
        return rest.exchange("/actuator/prometheus", HttpMethod.GET,
                new HttpEntity<>(headers(ADMIN, ADMIN, null)), String.class);
    }

    private JsonNode awaitStatus(String runId, String expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            ResponseEntity<JsonNode> response = getRun(runId);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            last = response.getBody();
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
            if (key.equals(step.path("stepKey").asText()) || key.equals(step.path("key").asText())) {
                return step;
            }
        }
        return null;
    }

    private static List<String> eventTypes(JsonNode run) {
        List<String> types = new ArrayList<>();
        run.path("events").forEach(event -> types.add(event.path("type").asText()));
        return types;
    }

    private static List<JsonNode> eventsOfType(JsonNode run, String type) {
        List<JsonNode> matching = new ArrayList<>();
        run.path("events").forEach(event -> {
            if (type.equals(event.path("type").asText())) {
                matching.add(event);
            }
        });
        return matching;
    }

    @Test
    void adminCanManuallyRetryAFailedHttpStepUntilItSucceeds() throws Exception {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", "retry-http-probe");
        definition.put("description", "HTTP step with one attempt for manual retry tests");
        definition.put("steps", List.of(
                Map.of(
                        "key", "fetch",
                        "type", "http",
                        "retry", Map.of("maxAttempts", 1, "initialDelayMs", 0, "multiplier", 1.0, "maxDelayMs", 0),
                        "http", Map.of(
                                "method", "GET",
                                "url", "{{ baseUrl }}/api/demo/crm/orders/ORD-2087?fault=transient",
                                "headers", Map.of("X-Run-Id", "{{ run.id }}"),
                                "timeoutSeconds", 5)),
                Map.of(
                        "key", "summarise",
                        "type", "llm",
                        "llm", Map.of("prompt", "Summarise order {{ input.orderId }}"))));
        ResponseEntity<JsonNode> registered = registerWorkflow(definition);
        assertThat(registered.getStatusCode().value()).as("register: %s", registered.getBody()).isEqualTo(201);

        ResponseEntity<JsonNode> created = submitRun("retry-http-probe", Map.of("orderId", "ORD-2087"),
                "retry-http-" + UUID.randomUUID());
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();

        // Attempt 1: the demo CRM returns 503 and maxAttempts=1 fails the run immediately.
        JsonNode failed = awaitStatus(runId, "FAILED", Duration.ofSeconds(15));
        JsonNode fetch = step(failed, "fetch");
        assertThat(fetch.path("status").asText()).isEqualTo("FAILED");
        assertThat(fetch.path("attempt").asInt()).isEqualTo(1);
        assertThat(fetch.path("maxAttempts").asInt()).isEqualTo(1);
        assertThat(fetch.path("error").asText()).contains("HTTP 503");
        assertThat(step(failed, "summarise")).isNull();
        assertThat(eventsOfType(failed, "step.retry_requested")).isEmpty();

        // Endpoint is ADMIN only: anonymous -> 401, requester/finance -> 403.
        ResponseEntity<JsonNode> anonymous = retry(runId, null, null);
        assertThat(anonymous.getStatusCode().value()).isEqualTo(401);
        assertThat(anonymous.getBody().path("error").path("code").asText()).isEqualTo("UNAUTHORIZED");
        ResponseEntity<JsonNode> requesterRetry = retry(runId, REQUESTER, REQUESTER);
        assertThat(requesterRetry.getStatusCode().value()).isEqualTo(403);
        assertThat(requesterRetry.getBody().path("error").path("code").asText()).isEqualTo("FORBIDDEN");
        ResponseEntity<JsonNode> financeRetry = retry(runId, FINANCE, FINANCE);
        assertThat(financeRetry.getStatusCode().value()).isEqualTo(403);
        ResponseEntity<JsonNode> unknown = rest.exchange("/api/runs/" + UUID.randomUUID() + "/retry", HttpMethod.POST,
                new HttpEntity<>(headers(ADMIN, ADMIN, null)), JsonNode.class);
        assertThat(unknown.getStatusCode().value()).isEqualTo(404);
        assertThat(unknown.getBody().path("error").path("code").asText()).isEqualTo("RUN_NOT_FOUND");

        // Manual retry #1: attempt stays 1 (fencing token), budget grows to 2; CRM call 2 still returns 503.
        ResponseEntity<JsonNode> firstRetry = retry(runId, ADMIN, ADMIN);
        assertThat(firstRetry.getStatusCode().value()).as("retry: %s", firstRetry.getBody()).isEqualTo(200);
        JsonNode failedAgain = awaitStatus(runId, "FAILED", Duration.ofSeconds(15));
        fetch = step(failedAgain, "fetch");
        assertThat(fetch.path("status").asText()).isEqualTo("FAILED");
        assertThat(fetch.path("attempt").asInt()).isEqualTo(2);
        assertThat(fetch.path("maxAttempts").asInt()).isEqualTo(2);
        assertThat(fetch.path("attempts")).hasSize(2);
        assertThat(eventTypes(failedAgain)).containsSubsequence("run.failed", "step.retry_requested",
                "step.attempt_failed", "step.failed", "run.failed");
        List<JsonNode> retries = eventsOfType(failedAgain, "step.retry_requested");
        assertThat(retries).hasSize(1);
        assertThat(retries.get(0).path("payload").path("step").asText()).isEqualTo("fetch");
        assertThat(retries.get(0).path("payload").path("index").asInt()).isZero();
        assertThat(retries.get(0).path("payload").path("attempt").asInt()).isEqualTo(1);
        assertThat(retries.get(0).path("payload").path("maxAttempts").asInt()).isEqualTo(2);
        assertThat(retries.get(0).path("payload").path("requestedBy").asText()).isEqualTo(ADMIN);
        assertThat(retries.get(0).path("payload").path("previousError").asText()).contains("HTTP 503");

        // Manual retry #2: CRM call 3 succeeds, the next step runs, and the run completes.
        ResponseEntity<JsonNode> secondRetry = retry(runId, ADMIN, ADMIN);
        assertThat(secondRetry.getStatusCode().value()).isEqualTo(200);
        JsonNode done = awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(15));
        fetch = step(done, "fetch");
        assertThat(fetch.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(fetch.path("attempt").asInt()).isEqualTo(3);
        assertThat(fetch.path("maxAttempts").asInt()).isEqualTo(3);
        assertThat(fetch.path("attempts")).hasSize(3);
        assertThat(fetch.path("output").isObject()).isTrue();
        assertThat(step(done, "summarise").path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(eventsOfType(done, "step.retry_requested")).hasSize(2);
        assertThat(eventTypes(done)).contains("step.succeeded", "run.succeeded");

        // A terminal SUCCEEDED run is no longer retryable.
        ResponseEntity<JsonNode> retryDone = retry(runId, ADMIN, ADMIN);
        assertThat(retryDone.getStatusCode().value()).isEqualTo(409);
        assertThat(retryDone.getBody().path("error").path("code").asText()).isEqualTo("RUN_NOT_FAILED");

        // The manual retries are counted (pre-registered counter, initial value 0).
        ResponseEntity<String> metrics = prometheus();
        assertThat(metrics.getStatusCode().value()).isEqualTo(200);
        assertThat(metrics.getBody()).contains("weft_steps_manual_retries_total");
        assertThat(metrics.getBody().lines()
                .filter(line -> line.startsWith("weft_steps_manual_retries_total")
                        && line.contains("type=\"http\""))
                .findFirst().orElseThrow())
                .endsWith(" 2.0");
    }

    @Test
    void adminRetryOfRejectedApprovalStartsAFreshRound() throws Exception {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", "retry-approval-probe");
        definition.put("description", "Approval step for manual retry tests");
        definition.put("steps", List.of(Map.of(
                "key", "gate",
                "type", "approval",
                "approval", Map.of(
                        "description", "Approve this test request?",
                        "timeoutSeconds", 60,
                        "approverRoles", List.of("REVIEWER"),
                        "requiredApprovals", 1,
                        "separationOfDuties", false))));
        assertThat(registerWorkflow(definition).getStatusCode().value()).isEqualTo(201);

        ResponseEntity<JsonNode> created = submitRun("retry-approval-probe", Map.of("amount", 1000),
                "retry-approval-" + UUID.randomUUID());
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();

        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(15));
        String gateId = step(waiting, "gate").path("id").asText();

        // A parked (non-failed) run cannot be retried.
        ResponseEntity<JsonNode> notFailed = retry(runId, ADMIN, ADMIN);
        assertThat(notFailed.getStatusCode().value()).isEqualTo(409);
        assertThat(notFailed.getBody().path("error").path("code").asText()).isEqualTo("RUN_NOT_FAILED");

        // Reviewer rejects -> run FAILED with one reject decision recorded.
        ResponseEntity<JsonNode> rejected = decide(runId, gateId, REVIEWER, "reject", "Missing receipt");
        assertThat(rejected.getStatusCode().value()).isEqualTo(200);
        assertThat(rejected.getBody().path("status").asText()).isEqualTo("FAILED");
        assertThat(step(rejected.getBody(), "gate").path("approvalDecisions")).hasSize(1);
        assertThat(step(rejected.getBody(), "gate").path("approvalDecisions").get(0).path("decision").asText())
                .isEqualTo("reject");

        // Admin retry clears the rejected round and re-parks the step with a fresh attempt budget.
        ResponseEntity<JsonNode> retried = retry(runId, ADMIN, ADMIN);
        assertThat(retried.getStatusCode().value()).as("retry: %s", retried.getBody()).isEqualTo(200);
        JsonNode parkedAgain = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(15));
        JsonNode gate = step(parkedAgain, "gate");
        assertThat(gate.path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(gate.path("attempt").asInt()).isEqualTo(2);
        assertThat(gate.path("maxAttempts").asInt()).isEqualTo(4); // 1 used + max(3, configured 1)
        assertThat(gate.path("approvalDecisions")).isEmpty();
        assertThat(gate.hasNonNull("output")).isFalse();
        assertThat(eventTypes(parkedAgain)).contains("approval.rejected", "step.retry_requested",
                "approval.requested");
        JsonNode retryEvent = eventsOfType(parkedAgain, "step.retry_requested").get(0);
        assertThat(retryEvent.path("payload").path("previousError").asText())
                .contains("Approval rejected by reviewer")
                .contains("Missing receipt");
        assertThat(retryEvent.path("payload").path("requestedBy").asText()).isEqualTo(ADMIN);

        // The fresh round can be approved normally; audit events from the prior round remain.
        ResponseEntity<JsonNode> approved = decide(runId, gateId, REVIEWER, "approve", "Receipt attached");
        assertThat(approved.getStatusCode().value()).isEqualTo(200);
        assertThat(approved.getBody().path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode gateDone = step(approved.getBody(), "gate");
        assertThat(gateDone.path("approvedBy").asText()).isEqualTo(REVIEWER);
        assertThat(gateDone.path("approvalDecisions")).hasSize(1);
        assertThat(gateDone.path("approvalDecisions").get(0).path("decision").asText()).isEqualTo("approve");
        assertThat(gateDone.path("output").path("approved").asBoolean()).isTrue();
        assertThat(eventTypes(approved.getBody())).contains("approval.rejected", "step.retry_requested",
                "approval.approved", "run.succeeded");
        assertThat(jdbc.sql("SELECT count(*) FROM approval_decisions WHERE step_run_id = ?::uuid")
                .param(gateId).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void retryFailsWithNoFailedStepWhenTheRunFailedOnACondition() throws Exception {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", "retry-condition-probe");
        definition.put("description", "Condition failure leaves no FAILED step row");
        definition.put("steps", List.of(Map.of(
                "key", "never",
                "type", "llm",
                "when", "input.missing.deep > 0",
                "llm", Map.of("prompt", "Never runs {{ input.missing }}"))));
        assertThat(registerWorkflow(definition).getStatusCode().value()).isEqualTo(201);

        ResponseEntity<JsonNode> created = submitRun("retry-condition-probe", Map.of("amount", 1),
                "retry-condition-" + UUID.randomUUID());
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getBody().path("status").asText()).isEqualTo("FAILED");
        String runId = created.getBody().path("id").asText();

        ResponseEntity<JsonNode> retried = retry(runId, ADMIN, ADMIN);
        assertThat(retried.getStatusCode().value()).isEqualTo(409);
        assertThat(retried.getBody().path("error").path("code").asText()).isEqualTo("NO_FAILED_STEP");
        assertThat(getRun(runId).getBody().path("status").asText()).isEqualTo("FAILED");
    }
}
