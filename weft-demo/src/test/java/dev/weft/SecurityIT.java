package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import dev.weft.support.AbstractEndToEndIT;
import java.time.Duration;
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
 * Full-stack Spring Security integration tests for the demo application: stateless HTTP
 * Basic via the demo accounts, JSON 401/403 envelopes, endpoint role gates, and the
 * role/quorum/separation-of-duties approval policies enforced through the HTTP API.
 */
class SecurityIT extends AbstractEndToEndIT {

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

    private static Map<String, Object> refundInput(int amount) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", "ORD-1042");
        input.put("customerName", "Aarav Sharma");
        input.put("amount", amount);
        input.put("message", "The headphones are faulty. Please refund.");
        input.put("fault", "none");
        return input;
    }

    private ResponseEntity<JsonNode> postRun(String user, Map<String, Object> input, String key) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflow", "refund-triage");
        body.put("input", input);
        return rest.exchange("/api/runs", HttpMethod.POST, new HttpEntity<>(body, headers(user, user, key)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getAs(String path, String user) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(user, user, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> decide(String runId, String stepId, String user, String decision, String comment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("comment", comment);
        return rest.exchange("/api/runs/" + runId + "/steps/" + stepId + "/decision", HttpMethod.POST,
                new HttpEntity<>(body, headers(user, user, null)), JsonNode.class);
    }

    private JsonNode awaitStatus(String runId, String expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            ResponseEntity<JsonNode> response = getAs("/api/runs/" + runId, REQUESTER);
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

    private String startAsRequester(int amount, String key) throws InterruptedException {
        ResponseEntity<JsonNode> created = postRun(REQUESTER, refundInput(amount), key);
        assertThat(created.getStatusCode().value()).as("create response: %s", created.getBody()).isEqualTo(201);
        return created.getBody().path("id").asText();
    }

    @Test
    void unauthenticatedApiRequestsGetJson401WithRequestIdWhileAssetsAndHealthStayPublic() {
        ResponseEntity<JsonNode> noAuth = rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(Map.of("workflow", "refund-triage", "input", Map.of()), headers(null, null, null)),
                JsonNode.class);
        assertThat(noAuth.getStatusCode().value()).isEqualTo(401);
        assertThat(noAuth.getBody().path("error").path("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(noAuth.getBody().path("requestId").asText()).isNotBlank();
        assertThat(noAuth.getHeaders().getFirst("X-Request-Id")).isEqualTo(noAuth.getBody().path("requestId").asText());
        assertThat(noAuth.getHeaders().getFirst("WWW-Authenticate")).contains("Basic");
        assertThat(noAuth.getBody().path("timestamp").asText()).isNotBlank();

        assertThat(getAs("/api/runs", null).getStatusCode().value()).isEqualTo(401);
        assertThat(getAs("/api/stats", null).getStatusCode().value()).isEqualTo(401);
        assertThat(getAs("/actuator/prometheus", null).getStatusCode().value()).isEqualTo(401);

        ResponseEntity<JsonNode> wrongPassword = rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(Map.of("workflow", "refund-triage", "input", Map.of()),
                        headers(REQUESTER, "wrong-password", null)), JsonNode.class);
        assertThat(wrongPassword.getStatusCode().value()).isEqualTo(401);
        assertThat(wrongPassword.getBody().path("error").path("code").asText()).isEqualTo("UNAUTHORIZED");

        // Dashboard/fetch clients opt out of the browser's native Basic-auth prompt: they send
        // X-Requested-With and receive the same JSON 401 without a WWW-Authenticate challenge.
        HttpHeaders ajax = headers(null, null, null);
        ajax.set("X-Requested-With", "XMLHttpRequest");
        ResponseEntity<JsonNode> ajax401 = rest.exchange("/api/stats", HttpMethod.GET, new HttpEntity<>(ajax), JsonNode.class);
        assertThat(ajax401.getStatusCode().value()).isEqualTo(401);
        assertThat(ajax401.getBody().path("error").path("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(ajax401.getHeaders().getFirst("WWW-Authenticate")).isNull();

        // Public surface: dashboard assets, bundled generic operations dashboard, health probe, demo stand-ins.
        assertThat(rest.getForEntity("/", String.class).getStatusCode().value()).isEqualTo(200);
        assertThat(rest.getForEntity("/app.js", String.class).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> controlRoom = rest.getForEntity("/weft", String.class);
        assertThat(controlRoom.getStatusCode().value()).isEqualTo(200);
        assertThat(controlRoom.getBody()).contains("weft control room").contains("weft-dashboard.js")
                .contains("Customize dashboard");
        ResponseEntity<String> controlRoomJs = rest.getForEntity("/weft/weft-dashboard.js", String.class);
        assertThat(controlRoomJs.getStatusCode().value()).isEqualTo(200);
        assertThat(controlRoomJs.getBody()).contains("Idempotency-Key").contains("/api/runs")
                .contains("/retry").contains("/decision").contains("/api/workflows");
        assertThat(rest.getForEntity("/weft/weft-dashboard.css", String.class).getStatusCode().value()).isEqualTo(200);
        assertThat(rest.getForEntity("/actuator/health", String.class).getStatusCode().value()).isEqualTo(200);
        assertThat(getAs("/api/demo/orders", null).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void roleGatesControlRunSubmissionWorkflowRegistrationAndMetrics() {
        // Finance is an approver but not a runner: cannot submit runs.
        ResponseEntity<JsonNode> financeSubmit = postRun(FINANCE, refundInput(199), "sec-finance-submit");
        assertThat(financeSubmit.getStatusCode().value()).isEqualTo(403);
        assertThat(financeSubmit.getBody().path("error").path("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(financeSubmit.getBody().path("requestId").asText()).isNotBlank();

        // A runner cannot register workflows (ADMIN only).
        Map<String, Object> definition = Map.of(
                "name", "admin-registered-flow", "description", "registered by admin in SecurityIT",
                "steps", List.of(Map.of("key", "ask", "type", "llm", "llm", Map.of("prompt", "Say hello"))));
        ResponseEntity<JsonNode> requesterRegister = rest.exchange("/api/workflows", HttpMethod.POST,
                new HttpEntity<>(definition, headers(REQUESTER, REQUESTER, null)), JsonNode.class);
        assertThat(requesterRegister.getStatusCode().value()).isEqualTo(403);
        assertThat(requesterRegister.getBody().path("error").path("code").asText()).isEqualTo("FORBIDDEN");

        ResponseEntity<JsonNode> adminRegister = rest.exchange("/api/workflows", HttpMethod.POST,
                new HttpEntity<>(definition, headers(ADMIN, ADMIN, null)), JsonNode.class);
        assertThat(adminRegister.getStatusCode().value()).isEqualTo(201);
        assertThat(adminRegister.getBody().path("name").asText()).isEqualTo("admin-registered-flow");
        assertThat(getAs("/api/workflows/admin-registered-flow", REQUESTER).getStatusCode().value()).isEqualTo(200);

        // Prometheus metrics require ADMIN.
        ResponseEntity<String> metrics = rest.exchange("/actuator/prometheus", HttpMethod.GET,
                new HttpEntity<>(headers(ADMIN, ADMIN, null)), String.class);
        assertThat(metrics.getStatusCode().value()).isEqualTo(200);
        assertThat(metrics.getBody()).contains("weft_approvals_pending").contains("jvm_memory_used_bytes");

        // Admin may submit runs too (hasAnyRole(RUNNER, ADMIN)).
        ResponseEntity<JsonNode> adminSubmit = postRun(ADMIN, refundInput(199), "sec-admin-submit");
        assertThat(adminSubmit.getStatusCode().value()).isEqualTo(201);
        assertThat(adminSubmit.getBody().path("createdBy").asText()).isEqualTo(ADMIN);
        jdbc.sql("DELETE FROM workflows WHERE name = 'admin-registered-flow'").update();
    }

    @Test
    void authenticatedApprovalFlowNeedsTwoDistinctEligibleApproversThroughHttp() throws Exception {
        String runId = startAsRequester(1499, "sec-quorum-1");
        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(20));
        assertThat(waiting.path("createdBy").asText()).isEqualTo(REQUESTER);
        String approvalStepId = step(waiting, "approval").path("id").asText();
        assertThat(step(waiting, "approval").path("approvalDecisions")).isEmpty();
        // Approval policy from the run snapshot is exposed to dashboards/UIs.
        assertThat(step(waiting, "approval").path("approvalsRequired").asInt()).isEqualTo(2);
        assertThat(step(waiting, "approval").path("separationOfDuties").asBoolean()).isTrue();
        assertThat(step(waiting, "approval").path("approvalTimeoutSeconds").asInt()).isEqualTo(3600);
        java.util.List<String> eligible = new java.util.ArrayList<>();
        step(waiting, "approval").path("approverRoles").forEach(n -> eligible.add(n.asText()));
        assertThat(eligible).containsExactly("REVIEWER", "FINANCE");

        // The requester has no REVIEWER/FINANCE role: 403 ROLE_REQUIRED.
        ResponseEntity<JsonNode> requesterDecision = decide(runId, approvalStepId, REQUESTER, "approve", "self");
        assertThat(requesterDecision.getStatusCode().value()).isEqualTo(403);
        assertThat(requesterDecision.getBody().path("error").path("code").asText()).isEqualTo("ROLE_REQUIRED");
        assertThat(requesterDecision.getBody().path("error").path("message").asText())
                .contains("requester").contains("FINANCE").contains("REVIEWER");

        // Unauthenticated decision: 401 before the service.
        ResponseEntity<JsonNode> anonymousDecision = rest.exchange(
                "/api/runs/" + runId + "/steps/" + approvalStepId + "/decision", HttpMethod.POST,
                new HttpEntity<>(Map.of("decision", "approve"), headers(null, null, null)), JsonNode.class);
        assertThat(anonymousDecision.getStatusCode().value()).isEqualTo(401);

        // First eligible approver: partial quorum recorded, run stays parked.
        ResponseEntity<JsonNode> first = decide(runId, approvalStepId, REVIEWER, "approve", "Order verified");
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getBody().path("status").asText()).isEqualTo("WAITING_APPROVAL");
        JsonNode afterFirst = step(first.getBody(), "approval");
        assertThat(afterFirst.path("approvalDecisions")).hasSize(1);
        assertThat(afterFirst.path("approvalDecisions").get(0).path("subject").asText()).isEqualTo(REVIEWER);
        java.util.List<String> roles = new java.util.ArrayList<>();
        afterFirst.path("approvalDecisions").get(0).path("roles").forEach(n -> roles.add(n.asText()));
        assertThat(roles).containsExactlyInAnyOrder("REVIEWER", "RUNNER");
        assertThat(afterFirst.path("approvedBy").asText()).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                .param(runId + ":issue_refund").query(Long.class).single()).isZero();

        // Second distinct eligible approver completes the quorum.
        ResponseEntity<JsonNode> second = decide(runId, approvalStepId, FINANCE, "approve", "Budget confirmed");
        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(second.getBody().path("status").asText()).isEqualTo("RUNNING");

        JsonNode done = awaitStatus(runId, "SUCCEEDED", Duration.ofSeconds(15));
        JsonNode approval = step(done, "approval");
        assertThat(approval.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(approval.path("approvedBy").asText()).isEqualTo(FINANCE);
        assertThat(approval.path("output").path("approved").asBoolean()).isTrue();
        assertThat(approval.path("output").path("requiredApprovals").asInt()).isEqualTo(2);
        assertThat(approval.path("output").path("approvers")).hasSize(2);
        assertThat(approval.path("output").path("approvers").get(0).asText()).isEqualTo(REVIEWER);
        assertThat(approval.path("output").path("approvers").get(1).asText()).isEqualTo(FINANCE);
        assertThat(approval.path("approvalDecisions")).hasSize(2);
        assertThat(step(done, "issue_refund").path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                .param(runId + ":issue_refund").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM approval_decisions WHERE step_run_id = ?::uuid")
                .param(approvalStepId).query(Long.class).single()).isEqualTo(2);

        // Re-deciding after completion is a conflict.
        ResponseEntity<JsonNode> again = decide(runId, approvalStepId, REVIEWER, "approve", "again");
        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(again.getBody().path("error").path("code").asText()).isEqualTo("APPROVAL_NOT_PENDING");
    }

    @Test
    void reviewerSubmittingTheirOwnRunCannotApproveItSeparationOfDuties() throws Exception {
        // reviewer has RUNNER + REVIEWER, so they can submit a run; SoD must block self-approval.
        ResponseEntity<JsonNode> created = postRun(REVIEWER, refundInput(1499), "sec-sod-" + UUID.randomUUID());
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();
        assertThat(created.getBody().path("createdBy").asText()).isEqualTo(REVIEWER);

        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(20));
        String approvalStepId = step(waiting, "approval").path("id").asText();

        ResponseEntity<JsonNode> selfApproval = decide(runId, approvalStepId, REVIEWER, "approve", "approving my own");
        assertThat(selfApproval.getStatusCode().value()).isEqualTo(403);
        assertThat(selfApproval.getBody().path("error").path("code").asText()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        assertThat(selfApproval.getBody().path("error").path("message").asText()).contains(REVIEWER);
        assertThat(step(getAs("/api/runs/" + runId, REVIEWER).getBody(), "approval").path("approvalDecisions")).isEmpty();

        // Finance can still cast one vote, but the requester remains ineligible, so the quorum
        // of two distinct eligible approvers cannot be completed by reviewer + finance.
        ResponseEntity<JsonNode> financeVote = decide(runId, approvalStepId, FINANCE, "approve", "one of two");
        assertThat(financeVote.getStatusCode().value()).isEqualTo(200);
        assertThat(financeVote.getBody().path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(step(financeVote.getBody(), "approval").path("approvalDecisions")).hasSize(1);
        assertThat(step(financeVote.getBody(), "approval").path("approvalDecisions").get(0).path("subject").asText())
                .isEqualTo(FINANCE);

        ResponseEntity<JsonNode> secondSelf = decide(runId, approvalStepId, REVIEWER, "approve", "still me");
        assertThat(secondSelf.getStatusCode().value()).isEqualTo(403);
        assertThat(secondSelf.getBody().path("error").path("code").asText()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
    }

    @Test
    void reviewerRejectionVetoesTheRequestThroughHttp() throws Exception {
        String runId = startAsRequester(1499, "sec-reject-1");
        JsonNode waiting = awaitStatus(runId, "WAITING_APPROVAL", Duration.ofSeconds(20));
        String approvalStepId = step(waiting, "approval").path("id").asText();

        ResponseEntity<JsonNode> rejected = decide(runId, approvalStepId, REVIEWER, "reject", "Suspicious claim");
        assertThat(rejected.getStatusCode().value()).isEqualTo(200);
        assertThat(rejected.getBody().path("status").asText()).isEqualTo("FAILED");
        assertThat(rejected.getBody().path("error").asText())
                .contains("Approval rejected by reviewer")
                .contains("Suspicious claim");
        JsonNode approval = step(rejected.getBody(), "approval");
        assertThat(approval.path("status").asText()).isEqualTo("FAILED");
        assertThat(approval.path("approvalDecisions")).hasSize(1);
        assertThat(approval.path("approvalDecisions").get(0).path("decision").asText()).isEqualTo("reject");
        assertThat(step(rejected.getBody(), "issue_refund")).isNull();
        assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds").query(Long.class).single()).isZero();
    }
}
