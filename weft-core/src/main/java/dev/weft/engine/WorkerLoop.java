package dev.weft.engine;

import dev.weft.agent.AgentLoopExecutor;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.executor.HttpExecutor;
import dev.weft.executor.HttpStepException;
import dev.weft.executor.LlmException;
import dev.weft.executor.LlmExecutor;
import dev.weft.run.RunRow;
import dev.weft.run.RunStatus;
import dev.weft.run.RunStore;
import dev.weft.run.StepRow;
import dev.weft.run.StepStore;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolException;
import dev.weft.tool.ToolExecutor;
import dev.weft.workflow.ApprovalConfig;
import dev.weft.workflow.StepDefinition;
import jakarta.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Polling worker loop. A bounded number of virtual threads execute I/O-bound steps;
 * the semaphore caps concurrency per instance, while PostgreSQL leases coordinate
 * any number of instances.
 *
 * <p>Declarative steps ({@code llm}, {@code http}, {@code approval}) run here. A
 * {@code tool} step dispatches to a code-registered {@link dev.weft.tool.StepHandler}
 * through {@link ToolExecutor}, receiving a typed {@link StepContext}.
 */
public class WorkerLoop {

    private static final Logger log = LoggerFactory.getLogger(WorkerLoop.class);

    private final WeftProperties properties;
    private final StepLifecycleService lifecycle;
    private final RunStore runs;
    private final StepStore steps;
    private final LlmExecutor llmExecutor;
    private final HttpExecutor httpExecutor;
    private final ToolExecutor toolExecutor;
    private final AgentLoopExecutor agentExecutor;
    private final Expressions expressions;
    private final JsonCodec json;
    private final ExecutorService stepExecutor;
    private final Semaphore permits;
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
    private final String workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);

    /**
     * Backwards-compatible constructor for embeds/tests without an agent executor; an
     * {@code agent} step claimed by such a worker fails with a clear error.
     */
    public WorkerLoop(WeftProperties properties, StepLifecycleService lifecycle, RunStore runs, StepStore steps,
                      LlmExecutor llmExecutor, HttpExecutor httpExecutor, ToolExecutor toolExecutor,
                      Expressions expressions, JsonCodec json, ExecutorService stepExecutor) {
        this(properties, lifecycle, runs, steps, llmExecutor, httpExecutor, toolExecutor, null, expressions, json,
                stepExecutor);
    }

    public WorkerLoop(WeftProperties properties, StepLifecycleService lifecycle, RunStore runs, StepStore steps,
                      LlmExecutor llmExecutor, HttpExecutor httpExecutor, ToolExecutor toolExecutor,
                      AgentLoopExecutor agentExecutor, Expressions expressions, JsonCodec json,
                      ExecutorService stepExecutor) {
        this.properties = properties;
        this.lifecycle = lifecycle;
        this.runs = runs;
        this.steps = steps;
        this.llmExecutor = llmExecutor;
        this.httpExecutor = httpExecutor;
        this.toolExecutor = toolExecutor;
        this.agentExecutor = agentExecutor;
        this.expressions = expressions;
        this.json = json;
        this.stepExecutor = stepExecutor;
        this.permits = new Semaphore(Math.max(1, properties.worker().concurrency()));
    }

    @PostConstruct
    void announce() {
        log.info("Worker {} online (enabled={}, concurrency={}, lease={} ms)",
                workerId, properties.worker().enabled(), Math.max(1, properties.worker().concurrency()),
                properties.worker().leaseDurationMs());
    }

    public String workerId() {
        return workerId;
    }

    @Scheduled(fixedDelayString = "${weft.worker.poll-interval-ms:100}",
            initialDelayString = "${weft.worker.poll-interval-ms:100}")
    public void poll() {
        if (!properties.worker().enabled()) {
            return;
        }
        int claimed = 0;
        while (claimed < properties.worker().concurrency() && permits.tryAcquire()) {
            Optional<StepRow> next;
            try {
                next = lifecycle.claim(workerId);
            } catch (RuntimeException e) {
                permits.release();
                log.error("Failed to claim a step; will retry on next poll", e);
                return;
            }
            if (next.isEmpty()) {
                permits.release();
                return;
            }
            StepRow step = next.get();
            claimed++;
            inFlight.add(step.id());
            try {
                stepExecutor.submit(() -> runClaimed(step));
            } catch (RejectedExecutionException e) {
                inFlight.remove(step.id());
                permits.release();
                log.warn("Step executor is shutting down; claimed step {} will be recovered after lease expiry", step.id());
                return;
            }
        }
    }

    private void runClaimed(StepRow step) {
        MDC.put("runId", step.runId().toString());
        MDC.put("stepId", step.stepKey());
        long startedNanos = System.nanoTime();
        try {
            Optional<RunRow> maybeRun = runs.findById(step.runId());
            if (maybeRun.isEmpty()) {
                log.warn("Claimed step {} but run {} no longer exists", step.id(), step.runId());
                return;
            }
            RunRow run = maybeRun.get();
            if (run.status() != RunStatus.RUNNING) {
                log.warn("Claimed step {} for run {} in status {}; skipping execution", step.id(), run.id(), run.status());
                return;
            }
            StepDefinition definition = run.definition().steps().get(step.stepIndex());
            Map<String, Object> root = evaluationContext(run, step);
            switch (definition.type()) {
                case LLM -> executeLlm(step, definition, root, startedNanos);
                case HTTP -> executeHttp(step, definition, root, startedNanos);
                case APPROVAL -> parkApproval(step, definition, root, startedNanos);
                case TOOL -> executeTool(step, definition, run, startedNanos);
                case AGENT -> executeAgent(step, definition, run, root, startedNanos);
            }
        } catch (Throwable unexpected) {
            log.error("Unexpected worker error on step {}; treating as a non-retryable failure", step.id(), unexpected);
            failSafely(step, "Unexpected worker error: " + Advancer.rootMessage(unexpected), false, elapsedMs(startedNanos));
        } finally {
            inFlight.remove(step.id());
            permits.release();
            MDC.remove("runId");
            MDC.remove("stepId");
            // Self-clock: a finished step usually queues the next one, so sweep for
            // immediately claimable work instead of waiting for the next poll tick.
            // The scheduled poll remains the safety net for delayed retries and
            // leases that were abandoned by a crashed instance.
            if (properties.worker().enabled()) {
                try {
                    poll();
                } catch (RuntimeException e) {
                    log.warn("Immediate claim sweep after completion failed: {}", e.getMessage());
                }
            }
        }
    }

    private void executeLlm(StepRow step, StepDefinition definition, Map<String, Object> root, long startedNanos) {
        try {
            StepResult result = llmExecutor.execute(definition, root);
            lifecycle.complete(step, workerId, result);
        } catch (LlmException e) {
            failSafely(step, e.getMessage(), e.retryable(), elapsedMs(startedNanos));
        } catch (RuntimeException e) {
            log.error("LLM step {} crashed unexpectedly", step.id(), e);
            failSafely(step, "Unexpected LLM step error: " + Advancer.rootMessage(e), false, elapsedMs(startedNanos));
        }
    }

    private void executeHttp(StepRow step, StepDefinition definition, Map<String, Object> root, long startedNanos) {
        try {
            StepResult result = httpExecutor.execute(definition, root);
            lifecycle.complete(step, workerId, result);
        } catch (HttpStepException e) {
            failSafely(step, e.getMessage(), e.retryable(), elapsedMs(startedNanos));
        } catch (RuntimeException e) {
            log.error("HTTP step {} crashed unexpectedly", step.id(), e);
            failSafely(step, "Unexpected HTTP step error: " + Advancer.rootMessage(e), false, elapsedMs(startedNanos));
        }
    }

    private void executeTool(StepRow step, StepDefinition definition, RunRow run, long startedNanos) {
        try {
            StepContext context = new StepContext(json, run.id(), run.workflowName(), run.workflowVersion(),
                    step.stepKey(), step.attempt(), run.input(), committedOutputs(run.context()), properties.baseUrl());
            StepResult result = toolExecutor.execute(definition, context);
            lifecycle.complete(step, workerId, result);
        } catch (ToolException e) {
            failSafely(step, e.getMessage(), e.retryable(), elapsedMs(startedNanos));
        } catch (RuntimeException e) {
            log.error("Tool step {} crashed unexpectedly", step.id(), e);
            failSafely(step, "Unexpected tool step error: " + Advancer.rootMessage(e), false, elapsedMs(startedNanos));
        }
    }

    private void executeAgent(StepRow step, StepDefinition definition, RunRow run, Map<String, Object> root,
                              long startedNanos) {
        if (agentExecutor == null) {
            failSafely(step, "No AgentLoopExecutor is configured for this worker", false, elapsedMs(startedNanos));
            return;
        }
        try {
            agentExecutor.execute(step, definition, root, run, workerId);
        } catch (RuntimeException e) {
            log.error("Agent step {} crashed unexpectedly", step.id(), e);
            failSafely(step, "Unexpected agent step error: " + Advancer.rootMessage(e), false, elapsedMs(startedNanos));
        }
    }

    private void parkApproval(StepRow step, StepDefinition definition, Map<String, Object> root, long startedNanos) {
        ApprovalConfig approval = definition.approval();
        String prompt;
        try {
            String template = approval != null && approval.description() != null && !approval.description().isBlank()
                    ? approval.description()
                    : "Approve step '" + definition.label() + "'?";
            prompt = expressions.render(template, root);
        } catch (RuntimeException e) {
            failSafely(step, "Unable to render approval prompt: " + Advancer.rootMessage(e), false, elapsedMs(startedNanos));
            return;
        }
        int timeoutSeconds = approval == null ? 3600 : approval.timeoutOrDefault();
        try {
            lifecycle.parkForApproval(step, workerId, prompt, timeoutSeconds);
        } catch (RuntimeException e) {
            log.error("Failed to park approval step {}", step.id(), e);
            failSafely(step, "Unable to persist approval request: " + Advancer.rootMessage(e), true, elapsedMs(startedNanos));
        }
    }

    private void failSafely(StepRow step, String error, boolean retryable, long durationMs) {
        double jitter = ThreadLocalRandom.current().nextDouble(0.8, 1.2);
        try {
            lifecycle.fail(step, workerId, safeError(error), retryable, durationMs, jitter);
        } catch (RuntimeException e) {
            log.error("Failed to persist failure for step {}; the lease reaper will recover it", step.id(), e);
        }
    }

    private Map<String, Object> evaluationContext(RunRow run, StepRow step) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("input", run.input());
        Object persistentSteps = run.context().get("steps");
        root.put("steps", persistentSteps instanceof Map<?, ?> ? persistentSteps : Map.of());
        Map<String, Object> runMeta = new LinkedHashMap<>();
        runMeta.put("id", run.id().toString());
        runMeta.put("workflow", run.workflowName());
        runMeta.put("version", run.workflowVersion());
        runMeta.put("attempt", step.attempt());
        root.put("run", runMeta);
        root.put("attempt", step.attempt());
        root.put("baseUrl", properties.baseUrl());
        return root;
    }

    /**
     * Outputs committed by earlier steps, keyed by step key. Only these are visible to
     * tools; inputs and uncommitted attempts never are.
     */
    private static Map<String, Object> committedOutputs(Map<String, Object> context) {
        Map<String, Object> outputs = new LinkedHashMap<>();
        Object steps = context == null ? null : context.get("steps");
        if (steps instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> stepEntry && stepEntry.containsKey("output")) {
                    outputs.put(String.valueOf(entry.getKey()), stepEntry.get("output"));
                }
            }
        }
        return outputs;
    }

    /**
     * Extends the lease of every step this worker is still executing. If a
     * heartbeat is lost and another worker takes over, the fencing check in
     * StepLifecycleService rejects this worker's late result.
     */
    @Scheduled(fixedDelayString = "${weft.worker.heartbeat-interval-ms:2000}",
            initialDelayString = "${weft.worker.heartbeat-interval-ms:2000}")
    public void heartbeat() {
        if (!properties.worker().enabled()) {
            return;
        }
        for (UUID stepId : inFlight) {
            try {
                int updated = steps.heartbeat(stepId, workerId, properties.worker().leaseDurationMs());
                if (updated == 0) {
                    log.warn("Lost lease on step {}; any late result will be discarded", stepId);
                }
            } catch (RuntimeException e) {
                log.warn("Heartbeat failed for step {}: {}", stepId, e.getMessage());
            }
        }
    }

    @Scheduled(fixedDelayString = "${weft.worker.reaper-interval-ms:2000}",
            initialDelayString = "${weft.worker.reaper-interval-ms:2000}")
    public void reap() {
        if (!properties.worker().enabled()) {
            return;
        }
        try {
            lifecycle.recoverExpiredLeases();
            lifecycle.expireApprovals();
        } catch (RuntimeException e) {
            log.error("Reaper sweep failed; will retry", e);
        }
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    private static String safeError(String error) {
        if (error == null || error.isBlank()) {
            return "Step failed without an error message";
        }
        String flat = error.replaceAll("[\\r\\n\\t]+", " ").trim();
        return flat.length() <= 600 ? flat : flat.substring(0, 600) + "...";
    }
}
