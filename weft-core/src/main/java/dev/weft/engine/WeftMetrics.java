package dev.weft.engine;

import dev.weft.run.RunStatus;
import dev.weft.run.StepStore;
import dev.weft.workflow.StepType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.List;

/**
 * Every metric goes through this class so names and tags stay consistent between
 * the engine and the provisioned Grafana dashboard. Prometheus names are the
 * dotted Micrometer names with '_' separators (weft.step.duration -> weft_step_duration_seconds).
 */
public class WeftMetrics {

    private final MeterRegistry registry;

    public WeftMetrics(MeterRegistry registry, StepStore steps) {
        this.registry = registry;
        Gauge.builder("weft.approvals.pending", steps, StepStore::countWaitingApproval)
                .description("Approval steps currently waiting for a human decision")
                .register(registry);
        preRegisterZeroCounters(registry);
    }

    /**
     * Micrometer only creates a counter when it is first incremented, so
     * {@code sum(weft_runs_finished_total{status="FAILED"})} and similar zero-event queries
     * would return "No data" until the first failure or expiry. Register the known
     * tag combinations up front at zero so dashboards show 0 on a healthy system.
     */
    private static void preRegisterZeroCounters(MeterRegistry registry) {
        Counter.builder("weft.steps.stale_completions").register(registry);
        Counter.builder("weft.approvals.requested").register(registry);
        for (StepType type : StepType.values()) {
            Counter.builder("weft.steps.manual_retries").tag("type", type.wire()).register(registry);
            for (String outcome : List.of("succeeded", "failed", "lease_expired")) {
                Counter.builder("weft.steps.attempts")
                        .tag("type", type.wire()).tag("outcome", outcome).register(registry);
            }
            for (String reason : List.of("error", "lease_expired")) {
                Counter.builder("weft.steps.retries")
                        .tag("type", type.wire()).tag("reason", reason).register(registry);
            }
            Counter.builder("weft.steps.skipped").tag("type", type.wire()).register(registry);
        }
        for (String decision : List.of("approve", "reject")) {
            Counter.builder("weft.approvals.votes").tag("decision", decision).register(registry);
        }
        for (String decision : List.of("approved", "rejected", "expired")) {
            Counter.builder("weft.approvals.decisions").tag("decision", decision).register(registry);
        }
        for (String outcome : List.of("final", "tools")) {
            Counter.builder("weft.agent.turns").tag("outcome", outcome).register(registry);
        }
        for (String outcome : List.of("requested", "approved", "rejected", "expired")) {
            Counter.builder("weft.agent.tool.approvals").tag("outcome", outcome).register(registry);
        }
        for (String outcome : List.of("succeeded", "failed")) {
            Counter.builder("weft.agent.tool.calls").tag("tool", "none").tag("outcome", outcome).register(registry);
        }
    }

    public void runCreated(String workflow) {
        // Named "submitted", not "created": Micrometer's Prometheus naming convention
        // drops a trailing "created" from counter names, which would export as weft_runs_total.
        Counter.builder("weft.runs.submitted").tag("workflow", workflow).register(registry).increment();
    }

    public void runFinished(String workflow, RunStatus status) {
        Counter.builder("weft.runs.finished").tag("workflow", workflow).tag("status", status.name())
                .register(registry).increment();
    }

    public void stepSkipped(StepType type) {
        Counter.builder("weft.steps.skipped").tag("type", type.wire()).register(registry).increment();
    }

    public void attempt(StepType type, String outcome) {
        Counter.builder("weft.steps.attempts").tag("type", type.wire()).tag("outcome", outcome)
                .register(registry).increment();
    }

    public void stepDuration(StepType type, String status, long durationMs) {
        Timer.builder("weft.step.duration")
                .description("Execution time of a single step attempt")
                .publishPercentileHistogram()
                .tag("type", type.wire())
                .tag("status", status)
                .register(registry)
                .record(Duration.ofMillis(Math.max(0, durationMs)));
    }

    public void manualRetry(StepType type) {
        Counter.builder("weft.steps.manual_retries").tag("type", type.wire()).register(registry).increment();
    }

    public void retry(StepType type, String reason) {
        Counter.builder("weft.steps.retries").tag("type", type.wire()).tag("reason", reason)
                .register(registry).increment();
    }

    public void staleCompletion() {
        Counter.builder("weft.steps.stale_completions").register(registry).increment();
    }

    public void approvalRequested() {
        Counter.builder("weft.approvals.requested").register(registry).increment();
    }

    /**
     * Every individual approve/reject vote on an approval step, including partial approvals
     * recorded while a quorum is still being collected.
     */
    public void approvalVote(String decision) {
        Counter.builder("weft.approvals.votes").tag("decision", decision).register(registry).increment();
    }

    public void approvalDecided(String decision, long waitMs) {
        Counter.builder("weft.approvals.decisions").tag("decision", decision).register(registry).increment();
        Timer.builder("weft.approval.wait")
                .description("Time a run waited for a human approval decision")
                .publishPercentileHistogram()
                .tag("decision", decision)
                .register(registry)
                .record(Duration.ofMillis(Math.max(0, waitMs)));
    }

    /**
     * One durable agent model turn. {@code outcome} is {@code "tools"} when the model
     * requested tool calls and {@code "final"} when it produced a final answer.
     */
    public void agentTurn(String outcome) {
        Counter.builder("weft.agent.turns").tag("outcome", outcome).register(registry).increment();
    }

    /**
     * One executed agent tool call (successful or failed), with a latency timer so the
     * dashboard can show per-tool p50/p95 independently of the AOP tool metric.
     */
    public void agentToolCall(String tool, String outcome, long durationMs) {
        String safeTool = tool == null ? "unknown" : tool;
        Counter.builder("weft.agent.tool.calls").tag("tool", safeTool).tag("outcome", outcome)
                .register(registry).increment();
        Timer.builder("weft.agent.tool.duration")
                .description("Duration of a durable agent tool call, including failure/denial paths")
                .publishPercentileHistogram()
                .tag("tool", safeTool)
                .tag("outcome", outcome)
                .register(registry)
                .record(Duration.ofMillis(Math.max(0, durationMs)));
    }

    /**
     * Lifecycle of dynamic per-tool-call approvals: requested, approved, rejected, expired.
     */
    public void agentToolApproval(String outcome) {
        Counter.builder("weft.agent.tool.approvals").tag("outcome", outcome).register(registry).increment();
    }

    /**
     * A guardrail or budget stopped the agent: max_turns_exceeded, max_tool_calls_exceeded,
     * token_budget_exceeded, cost_budget_exceeded, loop_detected, invalid_output.
     */
    public void agentGuardrail(String reason) {
        Counter.builder("weft.agent.guardrails").tag("reason", reason == null ? "unknown" : reason)
                .register(registry).increment();
    }

    public void agentCompleted(String stopReason, int turns, int toolCalls) {
        Counter.builder("weft.agent.steps.completed").tag("stopReason", stopReason == null ? "unknown" : stopReason)
                .register(registry).increment();
        Counter.builder("weft.agent.step.turns").register(registry).increment(turns);
        Counter.builder("weft.agent.step.tool_calls").register(registry).increment(toolCalls);
    }

    public void llmUsage(String model, int promptTokens, int completionTokens, long costMicros) {
        String safeModel = model == null ? "unknown" : model;
        Counter.builder("weft.llm.tokens").tag("model", safeModel).tag("kind", "prompt")
                .register(registry).increment(promptTokens);
        Counter.builder("weft.llm.tokens").tag("model", safeModel).tag("kind", "completion")
                .register(registry).increment(completionTokens);
        Counter.builder("weft.llm.cost.micros").tag("model", safeModel).register(registry).increment(costMicros);
    }
}
