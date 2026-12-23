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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Full-stack tests of the durable {@code agent} step over the real HTTP API, real
 * workers, real PostgreSQL and real demo CRM/refund endpoints. Only the tool-calling
 * model is the deterministic offline mock, so every model turn is reproducible.
 */
class AgentIT extends AbstractEndToEndIT {

    private static final String REQUESTER = "requester";
    private static final String REVIEWER = "reviewer";
    private static final String FINANCE = "finance";
    private static final String ADMIN = "admin";

    @Autowired
    TestRestTemplate rest;

    private static HttpHeaders headers(String user, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBasicAuth(user, user);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }

    private static Map<String, Object> input() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", "ORD-2087");
        input.put("customerName", "Meera Iyer");
        input.put("amount", 199);
        input.put("message", "Bought by mistake, please refund.");
        return input;
    }

    private ResponseEntity<JsonNode> submit(String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflow", "support-agent");
        body.put("input", input());
        return rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(body, headers(REQUESTER, idempotencyKey)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path, String user) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(user, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> decide(String runId, String stepId, String user, String decision,
                                            String comment, String toolCallId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("comment", comment);
        if (toolCallId != null) {
            body.put("toolCallId", toolCallId);
        }
        return rest.exchange("/api/runs/" + runId + "/steps/" + stepId + "/decision", HttpMethod.POST,
                new HttpEntity<>(body, headers(user, null)), JsonNode.class);
    }

    private JsonNode awaitRun(String runId, String status, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            ResponseEntity<JsonNode> response = get("/api/runs/" + runId, REQUESTER);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            last = response.getBody();
            if (status.equals(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(40);
        }
        fail("Run " + runId + " did not reach " + status + " within " + timeout + "; last state: " + last);
        return null;
    }

    private static JsonNode step(JsonNode run, String key) {
        for (JsonNode step : run.path("steps")) {
            if (key.equals(step.path("key").asText()) || key.equals(step.path("stepKey").asText())) {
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

    private long refundCount() {
        Long count = jdbc.sql("SELECT count(*) FROM demo_refunds").query(Long.class).single();
        return count == null ? 0L : count;
    }

    @Test
    void parksForTwoPersonApprovalThenResumesAndIssuesExactlyOneRefund() throws Exception {
        ResponseEntity<JsonNode> created = submit("agent-happy-" + java.util.UUID.randomUUID());
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();
        JsonNode waiting = awaitRun(runId, "WAITING_APPROVAL", Duration.ofSeconds(15));
        JsonNode resolve = step(waiting, "resolve");
        assertThat(resolve.path("type").asText()).isEqualTo("agent");
        assertThat(resolve.path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(resolve.path("approvalPrompt").asText()).contains("refund of INR 199").contains("ORD-2087");
        assertThat(resolve.path("approvalsRequired").asInt()).isEqualTo(2);
        assertThat(resolve.path("approverRoles").toString()).contains("REVIEWER").contains("FINANCE");
        assertThat(resolve.path("separationOfDuties").asBoolean()).isTrue();
        assertThat(resolve.path("approvalTimeoutSeconds").asInt()).isEqualTo(3600);
        String stepId = resolve.path("id").asText();

        JsonNode agent = resolve.path("agent");
        assertThat(agent.path("status").asText()).isEqualTo("WAITING_TOOL_APPROVAL");
        assertThat(agent.path("turns").asInt()).isEqualTo(2);
        assertThat(agent.path("pendingToolCallId").asText()).isNotBlank();
        JsonNode calls = agent.path("toolCalls");
        assertThat(calls).hasSize(2);
        JsonNode lookup = calls.get(0);
        assertThat(lookup.path("tool").asText()).isEqualTo("get_order");
        assertThat(lookup.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(lookup.path("arguments").path("orderId").asText()).isEqualTo("ORD-2087");
        assertThat(lookup.path("idempotencyKey").asText())
                .isEqualTo(runId + ":resolve:" + lookup.path("toolCallId").asText());
        JsonNode refund = calls.get(1);
        assertThat(refund.path("tool").asText()).isEqualTo("issue_refund_for_order");
        assertThat(refund.path("status").asText()).isEqualTo("AWAITING_APPROVAL");
        assertThat(refund.path("idempotencyKey").asText())
                .isEqualTo(runId + ":resolve:" + refund.path("toolCallId").asText());
        assertThat(refund.path("arguments").path("amount").asDouble()).isEqualTo(199.0);
        assertThat(refund.path("approvalExpiresAt").isNull()).isFalse();

        // The transcript persists the system/user prompt, the assistant tool calls and
        // the tool result, so a resumed worker does not ask the model for them again.
        assertThat(agent.path("transcript").size()).isGreaterThanOrEqualTo(4);
        assertThat(agent.path("transcript").get(0).path("role").asText()).isEqualTo("system");
        assertThat(agent.path("transcript").get(1).path("role").asText()).isEqualTo("user");
        assertThat(agent.path("transcript").get(2).path("toolCalls").size()).isEqualTo(1);
        assertThat(agent.path("transcript").get(3).path("role").asText()).isEqualTo("tool");
        assertThat(agent.path("transcript").get(3).path("content").asText()).contains("ORD-2087");

        // No side effect before the human approval.
        assertThat(refundCount()).isZero();

        // The requester lacks REVIEWER/FINANCE (and separation of duties also forbids it).
        ResponseEntity<JsonNode> self = decide(runId, stepId, REQUESTER, "approve", "self", null);
        assertThat(self.getStatusCode().value()).isEqualTo(403);

        // A wrong toolCallId is rejected, the inferred one succeeds.
        ResponseEntity<JsonNode> mismatch = decide(runId, stepId, REVIEWER, "approve", "ok", "call-999");
        assertThat(mismatch.getStatusCode().value()).isEqualTo(409);
        assertThat(mismatch.getBody().path("error").path("code").asText()).isEqualTo("TOOL_CALL_MISMATCH");

        ResponseEntity<JsonNode> firstVote = decide(runId, stepId, REVIEWER, "approve", "Looks right", null);
        assertThat(firstVote.getStatusCode().value()).isEqualTo(200);
        assertThat(firstVote.getBody().path("status").asText()).isEqualTo("WAITING_APPROVAL");
        JsonNode afterVote = step(firstVote.getBody(), "resolve");
        assertThat(afterVote.path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(afterVote.path("agent").path("toolCalls").get(1).path("decisions")).hasSize(1);

        // Idempotent replay of the same vote is a no-op, a changed vote conflicts.
        ResponseEntity<JsonNode> replay = decide(runId, stepId, REVIEWER, "approve", "again", null);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(step(replay.getBody(), "resolve").path("agent").path("toolCalls").get(1).path("decisions")).hasSize(1);
        ResponseEntity<JsonNode> flip = decide(runId, stepId, REVIEWER, "reject", "changed mind", null);
        assertThat(flip.getStatusCode().value()).isEqualTo(409);
        assertThat(flip.getBody().path("error").path("code").asText()).isEqualTo("ALREADY_DECIDED");
        assertThat(refundCount()).isZero();

        // Second distinct approver completes the quorum and requeues the step.
        ResponseEntity<JsonNode> secondVote = decide(runId, stepId, FINANCE, "approve", "Finance approved", null);
        assertThat(secondVote.getStatusCode().value()).isEqualTo(200);

        JsonNode finished = awaitRun(runId, "SUCCEEDED", Duration.ofSeconds(20));
        JsonNode finishedResolve = step(finished, "resolve");
        assertThat(finishedResolve.path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode finishedAgent = finishedResolve.path("agent");
        assertThat(finishedAgent.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(finishedAgent.path("stopReason").asText()).isEqualTo("schema_output");
        assertThat(finishedAgent.path("turns").asInt()).isEqualTo(3);
        assertThat(finishedAgent.path("finalOutput").path("status").asText()).isEqualTo("issued");
        String refundId = finishedAgent.path("finalOutput").path("refundId").asText();
        assertThat(refundId).startsWith("RF-");
        assertThat(finishedAgent.path("finalOutput").path("summary").asText()).contains("ORD-2087");

        JsonNode finishedRefund = finishedAgent.path("toolCalls").get(1);
        assertThat(finishedRefund.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(finishedRefund.path("approvedBy").asText()).isEqualTo("finance");
        assertThat(finishedRefund.path("decisions")).hasSize(2);
        assertThat(finishedRefund.path("result").path("refundId").asText()).isEqualTo(refundId);

        // Exactly one side effect, keyed by the persisted idempotency key.
        assertThat(refundCount()).isEqualTo(1);
        String ledgerKey = jdbc.sql("SELECT idempotency_key FROM demo_refunds").query(String.class).single();
        assertThat(ledgerKey).isEqualTo(refund.path("idempotencyKey").asText());

        assertThat(step(finished, "reply").path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(step(finished, "reply").path("output").asText()).contains("RF-");

        List<String> events = eventTypes(finished);
        assertThat(events).contains(
                "agent.started",
                "agent.turn",
                "agent.tool_call.requested",
                "agent.tool_call.completed",
                "agent.tool_call.approval_requested",
                "agent.tool_call.approval_vote_recorded",
                "agent.tool_call.approved",
                "agent.completed",
                "step.succeeded",
                "run.succeeded");

        ResponseEntity<JsonNode> stats = get("/api/stats", REQUESTER);
        assertThat(stats.getStatusCode().value()).isEqualTo(200);
        assertThat(stats.getBody().path("agentSteps").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(stats.getBody().path("agentToolCalls").asLong()).isGreaterThanOrEqualTo(2);
        assertThat(stats.getBody().path("agentPendingToolApprovals").asLong()).isZero();
    }

    @Test
    void denialIsFedBackToTheModelAndTheRunStillCompletesWithoutARefund() throws Exception {
        ResponseEntity<JsonNode> created = submit("agent-deny-" + java.util.UUID.randomUUID());
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();
        JsonNode waiting = awaitRun(runId, "WAITING_APPROVAL", Duration.ofSeconds(15));
        JsonNode resolve = step(waiting, "resolve");
        String stepId = resolve.path("id").asText();
        String pendingCallId = resolve.path("agent").path("pendingToolCallId").asText();

        ResponseEntity<JsonNode> denied = decide(runId, stepId, REVIEWER, "reject",
                "Order is outside the refund window", null);
        assertThat(denied.getStatusCode().value()).isEqualTo(200);

        JsonNode finished = awaitRun(runId, "SUCCEEDED", Duration.ofSeconds(20));
        JsonNode agent = step(finished, "resolve").path("agent");
        assertThat(agent.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(agent.path("stopReason").asText()).isEqualTo("schema_output");
        assertThat(agent.path("finalOutput").path("status").asText()).isEqualTo("blocked");
        assertThat(agent.path("finalOutput").path("refundId").asText()).isEmpty();
        assertThat(agent.path("finalOutput").path("summary").asText()).contains("denied by reviewer");

        JsonNode refund = agent.path("toolCalls").get(1);
        assertThat(refund.path("status").asText()).isEqualTo("DENIED");
        assertThat(refund.path("approvedBy").asText()).isEqualTo("reviewer");
        assertThat(refund.path("error").asText()).contains("Order is outside the refund window");
        assertThat(refund.path("decisions").get(0).path("decision").asText()).isEqualTo("reject");

        // The denial was delivered as a tool message so the model could answer around it.
        boolean hasDeniedToolMessage = false;
        for (JsonNode message : agent.path("transcript")) {
            if ("tool".equals(message.path("role").asText())
                    && pendingCallId.equals(message.path("toolCallId").asText())
                    && message.path("content").asText().contains("denied")) {
                hasDeniedToolMessage = true;
            }
        }
        assertThat(hasDeniedToolMessage).isTrue();

        List<String> events = eventTypes(finished);
        assertThat(events).contains("agent.tool_call.denied", "agent.tool_call.denied_fed_back", "agent.completed");
        assertThat(events).doesNotContain("run.failed");
        assertThat(refundCount()).isZero();
        assertThat(step(finished, "reply").path("status").asText()).isEqualTo("SUCCEEDED");
    }
}
