package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import dev.weft.support.AbstractEndToEndIT;
import java.time.Duration;
import java.util.LinkedHashMap;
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
 * Flagship AI-agent showcase over the real HTTP stack: the durable {@code incident-response}
 * workflow investigates an incident with typed diagnostic tools, parks for on-call approval
 * before rolling back the suspect deploy, verifies health, emits a schema-validated
 * postmortem and drafts a stakeholder update. Rejecting the rollback is fed back to the
 * model, which finishes with a "blocked" mitigation instead of failing the run.
 */
class IncidentAgentIT extends AbstractEndToEndIT {

    private static final String REQUESTER = "requester";
    private static final String REVIEWER = "reviewer";

    @Autowired
    TestRestTemplate rest;

    private static HttpHeaders headers(String user, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (user != null) headers.setBasicAuth(user, user);
        if (idempotencyKey != null) headers.set("Idempotency-Key", idempotencyKey);
        return headers;
    }

    private static Map<String, Object> incidentInput(String incidentId, String reporter, String title, String symptom) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("incidentId", incidentId);
        input.put("reporter", reporter);
        input.put("title", title);
        input.put("symptom", symptom);
        return input;
    }

    private ResponseEntity<JsonNode> submit(Map<String, Object> input) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflow", "incident-response");
        body.put("input", input);
        return rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(body, headers(REQUESTER, "incident-" + UUID.randomUUID())), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(REQUESTER, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> decide(String runId, String stepId, String user, String decision, String comment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("comment", comment);
        return rest.exchange("/api/runs/" + runId + "/steps/" + stepId + "/decision", HttpMethod.POST,
                new HttpEntity<>(body, headers(user, null)), JsonNode.class);
    }

    private JsonNode awaitStatus(String runId, String expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            ResponseEntity<JsonNode> response = get("/api/runs/" + runId);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            last = response.getBody();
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

    private static JsonNode toolCall(JsonNode resolve, String tool) {
        for (JsonNode call : resolve.path("agent").path("toolCalls")) {
            if (tool.equals(call.path("tool").asText())) {
                return call;
            }
        }
        return null;
    }

    private long remediationCount(String incidentId) {
        Long count = jdbc.sql("SELECT count(*) FROM demo_remediations WHERE incident_id = ?")
                .param(incidentId).query(Long.class).single();
        return count == null ? 0L : count;
    }

    @Test
    void investigatesParksForRollbackApprovalThenExecutesOnceAndWritesPostmortem() throws Exception {
        ResponseEntity<JsonNode> created = submit(incidentInput("INC-2041", "on-call-bot",
                "Checkout 5xx spike after release 4.8.2", "p99 latency 2.4s and 18% HTTP 500s on POST /payments"));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();

        /* Diagnostics run automatically; the rollback tool call parks for on-call approval. */
        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(20));
        JsonNode resolve = step(waiting, "investigate");
        assertThat(resolve.path("type").asText()).isEqualTo("agent");
        assertThat(resolve.path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(resolve.path("approvalPrompt").asText()).contains("production rollback").contains("INC-2041");
        assertThat(resolve.path("approvalsRequired").asInt()).isEqualTo(1);
        assertThat(resolve.path("approverRoles").toString()).contains("REVIEWER").contains("ADMIN");
        assertThat(resolve.path("separationOfDuties").asBoolean()).isTrue();
        String stepId = resolve.path("id").asText();

        JsonNode agent = resolve.path("agent");
        assertThat(agent.path("status").asText()).isEqualTo("WAITING_TOOL_APPROVAL");
        assertThat(agent.path("turns").asInt()).isEqualTo(5);
        JsonNode calls = agent.path("toolCalls");
        assertThat(calls).hasSize(5);
        assertThat(calls.get(0).path("tool").asText()).isEqualTo("get_incident");
        assertThat(calls.get(0).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(calls.get(1).path("tool").asText()).isEqualTo("query_logs");
        assertThat(calls.get(1).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(calls.get(2).path("tool").asText()).isEqualTo("get_recent_deploys");
        assertThat(calls.get(2).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(calls.get(3).path("tool").asText()).isEqualTo("search_runbooks");
        assertThat(calls.get(3).path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode rollback = calls.get(4);
        assertThat(rollback.path("tool").asText()).isEqualTo("rollback_deployment");
        assertThat(rollback.path("status").asText()).isEqualTo("AWAITING_APPROVAL");
        assertThat(rollback.path("arguments").path("incidentId").asText()).isEqualTo("INC-2041");
        assertThat(rollback.path("arguments").path("service").asText()).isEqualTo("checkout-api");
        assertThat(rollback.path("arguments").path("targetVersion").asText()).isEqualTo("4.8.1");
        String key = runId + ":investigate:" + rollback.path("toolCallId").asText();
        assertThat(rollback.path("idempotencyKey").asText()).isEqualTo(key);
        assertThat(agent.path("pendingToolCallId").asText()).isEqualTo(rollback.path("toolCallId").asText());
        assertThat(remediationCount("INC-2041")).isZero();

        /* The requester cannot approve their own incident (role gate + separation of duties). */
        ResponseEntity<JsonNode> self = decide(runId, stepId, REQUESTER, "approve", "self");
        assertThat(self.getStatusCode().value()).isEqualTo(403);

        ResponseEntity<JsonNode> approved = decide(runId, stepId, REVIEWER, "approve", "Rollback approved");
        assertThat(approved.getStatusCode().value()).isEqualTo(200);

        JsonNode done = awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(20));
        JsonNode finished = step(done, "investigate");
        JsonNode finishedAgent = finished.path("agent");
        assertThat(finishedAgent.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(finishedAgent.path("stopReason").asText()).isEqualTo("schema_output");
        assertThat(finishedAgent.path("turns").asInt()).isEqualTo(7);
        assertThat(finishedAgent.path("toolCallCount").asInt()).isEqualTo(6);
        assertThat(finishedAgent.path("toolCalls")).hasSize(6);

        JsonNode finishedRollback = toolCall(finished, "rollback_deployment");
        assertThat(finishedRollback.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(finishedRollback.path("approvedBy").asText()).isEqualTo("reviewer");
        assertThat(finishedRollback.path("decisions")).hasSize(1);
        String remediationId = finishedRollback.path("result").path("remediationId").asText();
        assertThat(remediationId).startsWith("REM-");
        assertThat(finishedRollback.path("result").path("targetVersion").asText()).isEqualTo("4.8.1");
        assertThat(finishedRollback.path("result").path("replayed").asBoolean()).isFalse();
        JsonNode health = toolCall(finished, "check_service_health");
        assertThat(health.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(health.path("result").path("status").asText()).isEqualTo("healthy");

        JsonNode output = finishedAgent.path("finalOutput");
        assertThat(output.path("incidentId").asText()).isEqualTo("INC-2041");
        assertThat(output.path("service").asText()).isEqualTo("checkout-api");
        assertThat(output.path("severity").asText()).isEqualTo("high");
        assertThat(output.path("rootCause").asText()).contains("NullPointerException")
                .contains("PaymentIntentProcessor.applyRetryPolicy");
        assertThat(output.path("mitigation").path("action").asText()).isEqualTo("rollback_deployment");
        assertThat(output.path("mitigation").path("targetVersion").asText()).isEqualTo("4.8.1");
        assertThat(output.path("mitigation").path("status").asText()).isEqualTo("completed");
        assertThat(output.path("mitigation").path("remediationId").asText()).isEqualTo(remediationId);
        assertThat(output.path("summary").asText()).contains("Rolled checkout-api back to 4.8.1")
                .contains("service health is healthy");

        /* One remediation ledger row keyed by the agent's persisted tool-call idempotency key. */
        assertThat(remediationCount("INC-2041")).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT remediation_id FROM demo_remediations WHERE idempotency_key = ?")
                .param(key).query(String.class).single()).isEqualTo(remediationId);
        assertThat(jdbc.sql("SELECT service FROM demo_remediations WHERE idempotency_key = ?")
                .param(key).query(String.class).single()).isEqualTo("checkout-api");
        assertThat(jdbc.sql("SELECT target_version FROM demo_remediations WHERE idempotency_key = ?")
                .param(key).query(String.class).single()).isEqualTo("4.8.1");

        /* Replaying the same remediation key (crash-replay contract) returns the same remediation. */
        HttpHeaders replayHeaders = headers(null, key);
        Map<String, Object> replayBody = new LinkedHashMap<>();
        replayBody.put("action", "rollback_deployment");
        replayBody.put("service", "checkout-api");
        replayBody.put("targetVersion", "4.8.1");
        replayBody.put("reason", "crash replay check");
        ResponseEntity<JsonNode> replay = rest.exchange("/api/demo/incidents/INC-2041/remediations",
                HttpMethod.POST, new HttpEntity<>(replayBody, replayHeaders), JsonNode.class);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().path("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().path("remediationId").asText()).isEqualTo(remediationId);
        assertThat(remediationCount("INC-2041")).isEqualTo(1L);

        JsonNode statusUpdate = step(done, "status_update");
        assertThat(statusUpdate.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(statusUpdate.path("output").asText()).contains("INC-2041").contains("Root cause:")
                .contains("Mitigation (completed)");
        for (JsonNode event : done.path("events")) {
            boolean expected = switch (event.path("type").asText()) {
                case "agent.tool_call.approval_requested", "agent.tool_call.approved", "agent.completed" -> true;
                default -> false;
            };
            if (expected) {
                assertThat(event.path("payload").path("step").asText()).isEqualTo("investigate");
            }
        }
        ResponseEntity<JsonNode> stats = get("/api/stats");
        assertThat(stats.getStatusCode().value()).isEqualTo(200);
        assertThat(stats.getBody().path("remediationsInLedger").asLong()).isEqualTo(1L);
    }

    @Test
    void deniedRollbackIsFedBackAndRunCompletesWithBlockedMitigation() throws Exception {
        ResponseEntity<JsonNode> created = submit(incidentInput("INC-2042", "kube-events",
                "Catalog memory growth after cache rollout", "Pods OOMKilled every 40 minutes after release 7.1.0"));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();

        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(20));
        JsonNode resolve = step(waiting, "investigate");
        String stepId = resolve.path("id").asText();
        JsonNode rollback = toolCall(resolve, "rollback_deployment");
        assertThat(rollback.path("arguments").path("targetVersion").asText()).isEqualTo("7.0.9");

        ResponseEntity<JsonNode> rejected = decide(runId, stepId, REVIEWER, "reject",
                "Change freeze during peak sale; capture a heap profile first");
        assertThat(rejected.getStatusCode().value()).isEqualTo(200);

        JsonNode done = awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(20));
        JsonNode finished = step(done, "investigate");
        JsonNode agent = finished.path("agent");
        assertThat(agent.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(agent.path("stopReason").asText()).isEqualTo("schema_output");
        assertThat(agent.path("turns").asInt()).isEqualTo(6);
        assertThat(agent.path("toolCallCount").asInt()).isEqualTo(5);
        assertThat(agent.path("toolCalls")).hasSize(5);

        JsonNode denied = toolCall(finished, "rollback_deployment");
        assertThat(denied.path("status").asText()).isEqualTo("DENIED");
        assertThat(denied.path("approvedBy").asText()).isEqualTo("reviewer");
        assertThat(denied.path("error").asText()).contains("Change freeze during peak sale");
        assertThat(toolCall(finished, "check_service_health")).isNull();

        JsonNode output = agent.path("finalOutput");
        assertThat(output.path("incidentId").asText()).isEqualTo("INC-2042");
        assertThat(output.path("service").asText()).isEqualTo("catalog-api");
        assertThat(output.path("rootCause").asText()).contains("OutOfMemoryError");
        assertThat(output.path("mitigation").path("action").asText()).isEqualTo("rollback_deployment");
        assertThat(output.path("mitigation").path("targetVersion").asText()).isEqualTo("7.0.9");
        assertThat(output.path("mitigation").path("status").asText()).isEqualTo("blocked");
        assertThat(output.path("mitigation").path("remediationId").asText()).isEmpty();
        assertThat(output.path("summary").asText()).contains("denied by reviewer")
                .contains("Change freeze during peak sale").contains("No changes were made");
        assertThat(remediationCount("INC-2042")).isZero();

        JsonNode statusUpdate = step(done, "status_update");
        assertThat(statusUpdate.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(statusUpdate.path("output").asText()).contains("INC-2042").contains("Mitigation (blocked)");

        java.util.List<String> eventTypes = new java.util.ArrayList<>();
        done.path("events").forEach(event -> eventTypes.add(event.path("type").asText()));
        assertThat(eventTypes).contains("agent.tool_call.denied", "agent.tool_call.denied_fed_back",
                "agent.completed", "run.succeeded");
        assertThat(eventTypes).doesNotContain("run.failed");
        assertThat(done.path("createdBy").asText()).isEqualTo(REQUESTER);
    }
}
