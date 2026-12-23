package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import dev.weft.support.AbstractEndToEndIT;
import java.time.Duration;
import java.util.LinkedHashMap;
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
 * Exercises the dashboard-facing configuration APIs: tool catalog, read-only effective
 * config, reusable agent profiles (CRUD, validation, admin-only writes) and profile
 * resolution when a workflow references an agent profile.
 */
class AgentProfileIT extends AbstractEndToEndIT {

    private static final String REQUESTER = "requester";
    private static final String REVIEWER = "reviewer";
    private static final String FINANCE = "finance";
    private static final String ADMIN = "admin";
    private static final String PROFILE = "refund-policy";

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

    private ResponseEntity<JsonNode> get(String path, String user) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(user, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> post(String path, Object body, String user, String idempotencyKey) {
        return rest.exchange(path, HttpMethod.POST,
                new HttpEntity<>(body, headers(user, idempotencyKey)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> delete(String path, String user) {
        return rest.exchange(path, HttpMethod.DELETE, new HttpEntity<>(headers(user, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> decide(String runId, String stepId, String user, String decision, String comment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("comment", comment);
        return post("/api/runs/" + runId + "/steps/" + stepId + "/decision", body, user, null);
    }

    private JsonNode awaitStatus(String runId, String expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            ResponseEntity<JsonNode> response = get("/api/runs/" + runId, REQUESTER);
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

    private static Map<String, Object> profileConfig(int maxTurns) {
        Map<String, Object> approval = new LinkedHashMap<>();
        approval.put("description", "Approve the agent's refund of INR {{ input.amount }} for {{ input.orderId }}?");
        approval.put("timeoutSeconds", 3600);
        approval.put("approverRoles", java.util.List.of("REVIEWER", "FINANCE"));
        approval.put("requiredApprovals", 2);
        approval.put("separationOfDuties", true);

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("model", null);
        config.put("system", "You are a careful refund support agent. Return strict JSON: "
                + "{\"refundId\":\"\",\"status\":\"issued|blocked|not_issued\",\"summary\":\"one short sentence\"}.");
        config.put("prompt", null);
        config.put("temperature", 0.0);
        config.put("maxTokens", 300);
        config.put("tools", java.util.List.of("get_order", "issue_refund_for_order"));
        config.put("maxTurns", maxTurns);
        config.put("maxToolCalls", 4);
        config.put("maxIdenticalToolCalls", 2);
        config.put("expectJson", true);
        config.put("outputSchema", Map.of(
                "type", "object",
                "properties", Map.of(
                        "refundId", Map.of("type", "string"),
                        "status", Map.of("type", "string"),
                        "summary", Map.of("type", "string")),
                "required", java.util.List.of("refundId", "status", "summary"),
                "additionalProperties", false));
        config.put("toolApprovals", Map.of("issue_refund_for_order", approval));
        return config;
    }

    private static Map<String, Object> profileWorkflow() {
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("profile", PROFILE);
        agent.put("prompt", "Customer: {{ input.customerName }}\nOrder: {{ input.orderId }}\n"
                + "Refund amount (INR): {{ input.amount }}\nMessage: {{ input.message }}");
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("key", "resolve");
        step.put("name", "Resolve via profile");
        step.put("type", "agent");
        step.put("retry", Map.of("maxAttempts", 3, "initialDelayMs", 100, "multiplier", 2.0, "maxDelayMs", 1000));
        step.put("agent", agent);
        Map<String, Object> workflow = new LinkedHashMap<>();
        workflow.put("name", "profile-agent-flow");
        workflow.put("description", "Agent step configured through a reusable profile");
        workflow.put("steps", java.util.List.of(step));
        return workflow;
    }

    @Test
    void toolsCatalogConfigViewAndReusableAgentProfiles() throws Exception {
        /* 1. Tool catalog: registered tools with descriptions and JSON Schema. */
        ResponseEntity<JsonNode> tools = get("/api/tools", REQUESTER);
        assertThat(tools.getStatusCode().value()).isEqualTo(200);
        JsonNode getOrder = null;
        for (JsonNode tool : tools.getBody()) {
            if ("get_order".equals(tool.path("name").asText())) {
                getOrder = tool;
            }
        }
        assertThat(getOrder).isNotNull();
        assertThat(getOrder.path("typedArguments").asBoolean()).isTrue();
        assertThat(getOrder.path("inputSchema").path("properties").has("orderId")).isTrue();
        assertThat(getOrder.path("description").asText()).contains("order");

        /* 2. Effective configuration is ADMIN-only, read-only and masks secrets. */
        ResponseEntity<JsonNode> requesterConfig = get("/api/config", REQUESTER);
        assertThat(requesterConfig.getStatusCode().value()).isEqualTo(403);
        ResponseEntity<JsonNode> config = get("/api/config", ADMIN);
        assertThat(config.getStatusCode().value()).isEqualTo(200);
        assertThat(config.getBody().path("worker").path("concurrency").asInt()).isEqualTo(6);
        assertThat(config.getBody().path("llm").path("provider").asText()).isEqualTo("mock");
        assertThat(config.getBody().path("llm").has("apiKey")).isFalse();
        assertThat(config.getBody().path("llm").path("apiKeyConfigured").asBoolean()).isFalse();
        assertThat(config.getBody().path("engine").path("enabled").asBoolean()).isTrue();
        assertThat(config.getBody().path("notes").isArray()).isTrue();

        /* 3. Profiles: admin-only writes, validated against the same rules as agent steps. */
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("name", PROFILE);
        request.put("description", "Refund triage policy shared by support agents");
        request.put("config", profileConfig(6));
        assertThat(post("/api/agent-profiles", request, REQUESTER, null).getStatusCode().value()).isEqualTo(403);

        Map<String, Object> invalid = new LinkedHashMap<>(request);
        invalid.put("name", "bad-profile");
        invalid.put("config", Map.of("tools", java.util.List.of("no_such_tool"), "maxTurns", 4));
        ResponseEntity<JsonNode> invalidResponse = post("/api/agent-profiles", invalid, ADMIN, null);
        assertThat(invalidResponse.getStatusCode().value()).isEqualTo(400);
        assertThat(invalidResponse.getBody().path("error").path("code").asText()).isEqualTo("INVALID_AGENT_PROFILE");
        assertThat(invalidResponse.getBody().path("error").path("message").asText()).contains("unknown tool 'no_such_tool'");

        ResponseEntity<JsonNode> created = post("/api/agent-profiles", request, ADMIN, null);
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getBody().path("version").asInt()).isEqualTo(1);
        assertThat(created.getBody().path("config").path("prompt").isNull()
                || created.getBody().path("config").path("prompt").isMissingNode()).isTrue();
        assertThat(created.getBody().path("config").path("tools").size()).isEqualTo(2);

        ResponseEntity<JsonNode> list = get("/api/agent-profiles", REQUESTER);
        assertThat(list.getStatusCode().value()).isEqualTo(200);
        assertThat(list.getBody().toString()).contains(PROFILE);

        /* 4. Registering a workflow that references the profile resolves and snapshots the config. */
        ResponseEntity<JsonNode> registered = post("/api/workflows", profileWorkflow(), ADMIN, null);
        assertThat(registered.getStatusCode().value()).as("register: %s", registered.getBody()).isEqualTo(201);
        JsonNode resolvedAgent = step(registered.getBody(), "resolve").path("agent");
        assertThat(resolvedAgent.path("profile").isNull() || resolvedAgent.path("profile").isMissingNode()).isTrue();
        assertThat(resolvedAgent.path("prompt").asText()).contains("{{ input.orderId }}");
        assertThat(resolvedAgent.path("system").asText()).contains("careful refund support agent");
        assertThat(resolvedAgent.path("tools").toString()).contains("get_order").contains("issue_refund_for_order");
        assertThat(resolvedAgent.path("maxTurns").asInt()).isEqualTo(6);
        assertThat(resolvedAgent.path("toolApprovals").has("issue_refund_for_order")).isTrue();

        /* 5. Unknown profile is rejected at registration. */
        Map<String, Object> unknownWorkflow = profileWorkflow();
        unknownWorkflow.put("name", "missing-profile-flow");
        @SuppressWarnings("unchecked")
        Map<String, Object> unknownStep = new LinkedHashMap<>((Map<String, Object>) ((java.util.List<?>) unknownWorkflow.get("steps")).get(0));
        Map<String, Object> unknownAgent = new LinkedHashMap<>();
        unknownAgent.put("profile", "does-not-exist");
        unknownAgent.put("prompt", "Hi {{ input.orderId }}");
        unknownStep.put("agent", unknownAgent);
        unknownWorkflow.put("steps", java.util.List.of(unknownStep));
        ResponseEntity<JsonNode> unknown = post("/api/workflows", unknownWorkflow, ADMIN, null);
        assertThat(unknown.getStatusCode().value()).isEqualTo(400);
        assertThat(unknown.getBody().path("error").path("code").asText()).isEqualTo("UNKNOWN_AGENT_PROFILE");

        /* 6. A run executes the resolved profile config end to end. */
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", "ORD-2087");
        input.put("customerName", "Meera Iyer");
        input.put("amount", 199);
        input.put("message", "Bought by mistake, please refund.");
        ResponseEntity<JsonNode> runResponse = post("/api/runs",
                Map.of("workflow", "profile-agent-flow", "input", input), REQUESTER,
                "profile-flow-" + java.util.UUID.randomUUID());
        assertThat(runResponse.getStatusCode().value()).isEqualTo(201);
        String runId = runResponse.getBody().path("id").asText();
        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(20));
        JsonNode resolve = step(waiting, "resolve");
        assertThat(resolve.path("agent").path("toolCalls")).hasSize(2);
        assertThat(resolve.path("approvalsRequired").asInt()).isEqualTo(2);
        String stepId = resolve.path("id").asText();
        assertThat(decide(runId, stepId, REVIEWER, "approve", "profile reviewer").getStatusCode().value()).isEqualTo(200);
        assertThat(decide(runId, stepId, FINANCE, "approve", "profile finance").getStatusCode().value()).isEqualTo(200);
        JsonNode done = awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(20));
        JsonNode finished = step(done, "resolve").path("agent");
        assertThat(finished.path("finalOutput").path("status").asText()).isEqualTo("issued");
        String refundId = finished.path("finalOutput").path("refundId").asText();
        assertThat(refundId).startsWith("RF-");
        String key = runId + ":resolve:" + resolve.path("agent").path("toolCalls").get(1).path("toolCallId").asText();
        assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                .param(key).query(Long.class).single()).isEqualTo(1L);

        /* 7. Updating a profile bumps its version but does not mutate the workflow snapshot. */
        Map<String, Object> updated = new LinkedHashMap<>();
        updated.put("name", PROFILE);
        updated.put("description", "Tighter turn budget");
        updated.put("config", profileConfig(5));
        ResponseEntity<JsonNode> updatedResponse = post("/api/agent-profiles", updated, ADMIN, null);
        assertThat(updatedResponse.getStatusCode().value()).isEqualTo(201);
        assertThat(updatedResponse.getBody().path("version").asInt()).isEqualTo(2);
        JsonNode storedWorkflow = get("/api/workflows/profile-agent-flow", REQUESTER).getBody();
        assertThat(step(storedWorkflow, "resolve").path("agent").path("maxTurns").asInt()).isEqualTo(6);

        ResponseEntity<JsonNode> reRegistered = post("/api/workflows", profileWorkflow(), ADMIN, null);
        assertThat(reRegistered.getStatusCode().value()).isEqualTo(201);
        assertThat(step(reRegistered.getBody(), "resolve").path("agent").path("maxTurns").asInt()).isEqualTo(5);

        /* 8. Delete: editor-only, 403 for requester, 404 when absent. */
        assertThat(delete("/api/agent-profiles/" + PROFILE, REQUESTER).getStatusCode().value()).isEqualTo(403);
        assertThat(delete("/api/agent-profiles/" + PROFILE, ADMIN).getStatusCode().value()).isEqualTo(204);
        assertThat(get("/api/agent-profiles/" + PROFILE, ADMIN).getStatusCode().value()).isEqualTo(404);
        assertThat(delete("/api/agent-profiles/" + PROFILE, ADMIN).getStatusCode().value()).isEqualTo(404);
        assertThat(get("/api/workflows/profile-agent-flow", REQUESTER).getStatusCode().value()).isEqualTo(200);
    }
}
