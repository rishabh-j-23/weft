package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.AgentEvalIT.Scenario;
import dev.weft.support.AbstractEndToEndIT;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Runs the same 30 scenarios from {@link AgentEvalIT} through the fixed {@code refund-triage}
 * workflow and through the durable {@code support-agent} workflow, then compares task
 * correctness, run outcomes, refunds, human decisions, tool calls, tokens and cost.
 *
 * <p>Both workflows use the deterministic offline model, so the comparison isolates
 * orchestration/policy behaviour (guardrails, graceful error/denial handling, per-tool
 * approvals) rather than LLM quality.
 */
class AgentVsWorkflowEvalIT extends AbstractEndToEndIT {

    private static final String REQUESTER = "requester";
    private static final String REVIEWER = "reviewer";
    private static final String FINANCE = "finance";

    @Autowired
    TestRestTemplate rest;

    private final ObjectMapper mapper = new ObjectMapper();

    private record Outcome(String workflow, Scenario scenario, String runId, String runStatus, String error,
                           String finalStatus, String refundId, boolean taskCorrect, long refunds,
                           int humanDecisions, int turns, int toolCalls, long promptTokens, long completionTokens,
                           long costMicros, long durationMs, String detail) {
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

    private ResponseEntity<JsonNode> submit(String workflow, Scenario scenario) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", scenario.orderId());
        input.put("customerName", scenario.customer());
        input.put("amount", scenario.amount());
        input.put("message", scenario.message());
        if ("refund-triage".equals(workflow)) {
            input.put("fault", "none");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflow", workflow);
        body.put("input", input);
        return rest.exchange("/api/runs", HttpMethod.POST,
                new HttpEntity<>(body, headers(REQUESTER, workflow + "-cmp-" + scenario.id() + "-" + UUID.randomUUID())),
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

    private JsonNode awaitRun(String runId, Set<String> statuses, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = getRun(runId);
            if (statuses.contains(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(25);
        }
        fail("Run " + runId + " did not reach " + statuses + " within " + timeout + "; last: " + last);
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

    private long refundCount() {
        Long count = jdbc.sql("SELECT count(*) FROM demo_refunds").query(Long.class).single();
        return count == null ? 0L : count;
    }

    private void resetRuns() throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                jdbc.sql("TRUNCATE runs, demo_refunds, demo_remediations RESTART IDENTITY CASCADE").update();
                return;
            } catch (PessimisticLockingFailureException e) {
                if (attempt >= 40) {
                    throw e;
                }
                Thread.sleep(50);
            }
        }
    }

    private static long[] llmTotals(JsonNode run) {
        long prompt = 0;
        long completion = 0;
        long cost = 0;
        for (JsonNode step : run.path("steps")) {
            JsonNode llm = step.path("llm");
            if (llm.isObject()) {
                prompt += llm.path("promptTokens").asLong(0);
                completion += llm.path("completionTokens").asLong(0);
                cost += llm.path("costMicros").asLong(0);
            }
        }
        return new long[]{prompt, completion, cost};
    }

    /* ------------------------------------------------------------- agent side */

    private Outcome runAgent(Scenario scenario) throws Exception {
        long started = System.nanoTime();
        long refundsBefore = refundCount();
        ResponseEntity<JsonNode> created = submit("support-agent", scenario);
        assertThat(created.getStatusCode().value()).as("agent submit " + scenario.id()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();
        int humanDecisions = 0;

        JsonNode run = awaitRun(runId, Set.of("WAITING_APPROVAL", "SUCCEEDED", "FAILED"), Duration.ofSeconds(20));
        if ("WAITING_APPROVAL".equals(run.path("status").asText())) {
            JsonNode resolve = step(run, "resolve");
            String stepId = resolve.path("id").asText();
            if ("reject".equals(scenario.action())) {
                ResponseEntity<JsonNode> response = decide(runId, stepId, REVIEWER, "reject", scenario.comment());
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                humanDecisions = 1;
            } else {
                ResponseEntity<JsonNode> first = decide(runId, stepId, REVIEWER, "approve", "compare reviewer");
                assertThat(first.getStatusCode().value()).isEqualTo(200);
                ResponseEntity<JsonNode> second = decide(runId, stepId, FINANCE, "approve", "compare finance");
                assertThat(second.getStatusCode().value()).isEqualTo(200);
                humanDecisions = 2;
            }
        }
        JsonNode done = awaitRun(runId, Set.of("SUCCEEDED", "FAILED"), Duration.ofSeconds(20));
        JsonNode resolve = step(done, "resolve");
        JsonNode agent = resolve.path("agent");
        String finalStatus = agent.path("finalOutput").path("status").asText("");
        String refundId = agent.path("finalOutput").path("refundId").asText("");
        long refunds = refundCount() - refundsBefore;
        boolean correct = finalStatus.equals(scenario.expectedOutcome())
                && refunds == scenario.expectedRefunds()
                && "SUCCEEDED".equals(done.path("status").asText());
        long[] usage = llmTotals(done);
        String detail = finalStatus.isEmpty()
                ? done.path("error").asText("") : finalStatus + (refundId.isEmpty() ? "" : " " + refundId);
        return new Outcome("support-agent", scenario, runId, done.path("status").asText(),
                done.path("error").asText(""), finalStatus, refundId, correct, refunds, humanDecisions,
                agent.path("turns").asInt(0), agent.path("toolCallCount").asInt(0),
                usage[0], usage[1], usage[2], (System.nanoTime() - started) / 1_000_000L, truncate(detail, 160));
    }

    /* ------------------------------------------------------- fixed workflow side */

    private Outcome runFixed(Scenario scenario) throws Exception {
        long started = System.nanoTime();
        long refundsBefore = refundCount();
        ResponseEntity<JsonNode> created = submit("refund-triage", scenario);
        assertThat(created.getStatusCode().value()).as("fixed submit " + scenario.id()).isEqualTo(201);
        String runId = created.getBody().path("id").asText();
        int humanDecisions = 0;

        JsonNode run = awaitRun(runId, Set.of("WAITING_APPROVAL", "SUCCEEDED", "FAILED"), Duration.ofSeconds(20));
        if ("WAITING_APPROVAL".equals(run.path("status").asText())) {
            JsonNode approval = step(run, "approval");
            String stepId = approval.path("id").asText();
            if ("reject".equals(scenario.action())) {
                ResponseEntity<JsonNode> response = decide(runId, stepId, REVIEWER, "reject", scenario.comment());
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                humanDecisions = 1;
            } else {
                ResponseEntity<JsonNode> first = decide(runId, stepId, REVIEWER, "approve", "compare reviewer");
                assertThat(first.getStatusCode().value()).isEqualTo(200);
                ResponseEntity<JsonNode> second = decide(runId, stepId, FINANCE, "approve", "compare finance");
                assertThat(second.getStatusCode().value()).isEqualTo(200);
                humanDecisions = 2;
            }
        }
        JsonNode done = awaitRun(runId, Set.of("SUCCEEDED", "FAILED"), Duration.ofSeconds(20));
        long refunds = refundCount() - refundsBefore;
        boolean correct = refunds == scenario.expectedRefunds();
        JsonNode refundStep = step(done, "issue_refund");
        String refundId = "";
        String detail;
        if (refundStep != null && "SUCCEEDED".equals(refundStep.path("status").asText())) {
            refundId = refundStep.path("output").path("refundId").asText("");
            detail = "refund issued " + refundId;
        } else {
            // Pick the first failed step to explain why the fixed workflow stopped.
            String failedKey = "";
            String failedError = done.path("error").asText("");
            for (JsonNode step : done.path("steps")) {
                if ("FAILED".equals(step.path("status").asText())) {
                    failedKey = step.path("key").asText();
                    failedError = step.path("error").asText(failedError);
                    break;
                }
            }
            detail = failedKey.isEmpty() ? done.path("status").asText() : "failed at " + failedKey + ": " + failedError;
        }
        long toolSteps = 0;
        long turns = 0;
        for (JsonNode step : done.path("steps")) {
            if ("tool".equals(step.path("type").asText()) && !"SKIPPED".equals(step.path("status").asText())) {
                toolSteps++;
            }
            if ("llm".equals(step.path("type").asText())) {
                turns++;
            }
        }
        long[] usage = llmTotals(done);
        String finalStatus = refunds > 0 ? "issued" : (scenario.expectedRefunds() > 0 ? "not_issued" : "blocked");
        return new Outcome("refund-triage", scenario, runId, done.path("status").asText(),
                done.path("error").asText(""), finalStatus, refundId, correct, refunds, humanDecisions,
                (int) turns, (int) toolSteps, usage[0], usage[1], usage[2],
                (System.nanoTime() - started) / 1_000_000L, truncate(detail, 160));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String flat = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }

    /* -------------------------------------------------------------------- test */

    @Test
    void sameThirtyScenariosThroughDurableAgentAndFixedWorkflow() throws Exception {
        List<Scenario> scenarios = AgentEvalIT.scenarios();
        assertThat(scenarios).hasSize(30);

        List<Outcome> agentOutcomes = new ArrayList<>();
        long agentStart = System.nanoTime();
        for (Scenario scenario : scenarios) {
            agentOutcomes.add(runAgent(scenario));
        }
        long agentMs = (System.nanoTime() - agentStart) / 1_000_000L;

        resetRuns();
        List<Outcome> fixedOutcomes = new ArrayList<>();
        long fixedStart = System.nanoTime();
        for (Scenario scenario : scenarios) {
            fixedOutcomes.add(runFixed(scenario));
        }
        long fixedMs = (System.nanoTime() - fixedStart) / 1_000_000L;

        long agentCorrect = agentOutcomes.stream().filter(Outcome::taskCorrect).count();
        long fixedCorrect = fixedOutcomes.stream().filter(Outcome::taskCorrect).count();
        long agentSucceeded = agentOutcomes.stream().filter(o -> "SUCCEEDED".equals(o.runStatus())).count();
        long fixedSucceeded = fixedOutcomes.stream().filter(o -> "SUCCEEDED".equals(o.runStatus())).count();
        long agentRefunds = agentOutcomes.stream().mapToLong(Outcome::refunds).sum();
        long fixedRefunds = fixedOutcomes.stream().mapToLong(Outcome::refunds).sum();

        // Agent degrades gracefully: every run succeeds with a schema-valid outcome and correct task result.
        assertThat(agentCorrect).as("agent task-correct scenarios").isEqualTo(30);
        assertThat(agentSucceeded).as("agent runs succeeded").isEqualTo(30);
        assertThat(agentRefunds).as("agent refunds").isEqualTo(12);
        // The fixed workflow is cheaper but fails hard on denials and tool errors, and auto-refunds a
        // low-amount refund that the scenario expected a human to deny (its approval guard is amount-based).
        assertThat(fixedCorrect).as("fixed-workflow task-correct scenarios").isEqualTo(29);
        assertThat(fixedSucceeded).as("fixed-workflow runs succeeded").isEqualTo(13);
        assertThat(fixedRefunds).as("fixed-workflow refunds (includes one incorrect low-amount refund)").isEqualTo(13);
        Outcome policyMiss = fixedOutcomes.stream().filter(o -> !o.taskCorrect()).findFirst().orElseThrow();
        assertThat(policyMiss.scenario().id()).isEqualTo("E14");
        assertThat(policyMiss.scenario().kind()).isEqualTo("denied");
        assertThat(policyMiss.scenario().amount()).isEqualTo(199);
        assertThat(policyMiss.refunds()).isEqualTo(1);
        assertThat(policyMiss.detail()).contains("refund issued");

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("generatedAt", Instant.now().toString());
        summary.put("model", "mock deterministic (MockAgentModel / MockLlmProvider)");
        summary.put("scenarios", scenarios.size());
        summary.put("agent", totals(agentOutcomes, agentMs, agentSucceeded, agentCorrect));
        summary.put("fixedWorkflow", totals(fixedOutcomes, fixedMs, fixedSucceeded, fixedCorrect));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < scenarios.size(); i++) {
            Outcome agent = agentOutcomes.get(i);
            Outcome fixed = fixedOutcomes.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", scenario(i, scenarios).id());
            row.put("kind", scenario(i, scenarios).kind());
            row.put("expectedOutcome", scenario(i, scenarios).expectedOutcome());
            row.put("expectedRefunds", scenario(i, scenarios).expectedRefunds());
            row.put("agent", outcomeRow(agent));
            row.put("fixedWorkflow", outcomeRow(fixed));
            rows.add(row);
        }
        summary.put("results", rows);

        Path out = Path.of("target", "agent-vs-workflow-results.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(summary) + "\n");
        System.out.printf("AGENT VS FIXED: agent %d/30 correct (%d/%d succeeded, %d refunds) in %d ms; fixed %d/30 correct (%d/%d succeeded, %d refunds) in %d ms -> %s%n",
                agentCorrect, agentSucceeded, scenarios.size(), agentRefunds, agentMs,
                fixedCorrect, fixedSucceeded, scenarios.size(), fixedRefunds, fixedMs, out.toAbsolutePath());
    }

    private static Scenario scenario(int index, List<Scenario> scenarios) {
        return scenarios.get(index);
    }

    private static Map<String, Object> totals(List<Outcome> outcomes, long durationMs, long succeeded, long correct) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskCorrect", correct);
        map.put("runsSucceeded", succeeded);
        map.put("runsFailed", outcomes.size() - succeeded);
        map.put("refundsIssued", outcomes.stream().mapToLong(Outcome::refunds).sum());
        map.put("humanDecisions", outcomes.stream().mapToInt(Outcome::humanDecisions).sum());
        map.put("turnsOrModelSteps", outcomes.stream().mapToInt(Outcome::turns).sum());
        map.put("toolCalls", outcomes.stream().mapToInt(Outcome::toolCalls).sum());
        map.put("promptTokens", outcomes.stream().mapToLong(Outcome::promptTokens).sum());
        map.put("completionTokens", outcomes.stream().mapToLong(Outcome::completionTokens).sum());
        map.put("costMicros", outcomes.stream().mapToLong(Outcome::costMicros).sum());
        map.put("suiteDurationMs", durationMs);
        return map;
    }

    private static Map<String, Object> outcomeRow(Outcome outcome) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("runId", outcome.runId());
        row.put("runStatus", outcome.runStatus());
        row.put("finalStatus", outcome.finalStatus());
        row.put("refundId", outcome.refundId());
        row.put("taskCorrect", outcome.taskCorrect());
        row.put("refunds", outcome.refunds());
        row.put("humanDecisions", outcome.humanDecisions());
        row.put("turns", outcome.turns());
        row.put("toolCalls", outcome.toolCalls());
        row.put("promptTokens", outcome.promptTokens());
        row.put("completionTokens", outcome.completionTokens());
        row.put("costMicros", outcome.costMicros());
        row.put("durationMs", outcome.durationMs());
        row.put("detail", outcome.detail());
        row.put("error", outcome.error());
        return row;
    }
}
