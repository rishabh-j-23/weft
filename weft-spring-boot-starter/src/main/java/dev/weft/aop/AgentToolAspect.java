package dev.weft.aop;

import dev.weft.tool.AgentTool;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Cross-cutting observability for {@link AgentTool} methods, implemented with Spring
 * AOP: around every annotated tool invocation it records
 *
 * <ul>
 *   <li>a {@code weft.tool.invocations} counter tagged by {@code tool} and {@code outcome}
 *       ({@code success} / {@code error}), and</li>
 *   <li>a {@code weft.tool.duration} timer tagged the same way, with percentile
 *       histograms so Grafana/Prometheus can show p50/p95/p99 per tool, and</li>
 *   <li>a log line with tool name, duration, and the run id from MDC (the worker loop
 *       populates {@code runId} and {@code stepId} for every step it executes).</li>
 * </ul>
 *
 * <p>Metrics failures never affect tool execution: instrumentation errors are caught
 * and logged at debug level. The aspect is intentionally thin - retries, leasing and
 * persistence stay in the engine.
 */
@Aspect
public class AgentToolAspect {

    private static final Logger log = LoggerFactory.getLogger(AgentToolAspect.class);

    private final MeterRegistry registry;

    public AgentToolAspect(MeterRegistry registry) {
        this.registry = registry;
    }

    @Around("@annotation(tool)")
    public Object around(ProceedingJoinPoint pjp, AgentTool tool) throws Throwable {
        String toolName = tool.name().isBlank() ? pjp.getSignature().getName() : tool.name().trim();
        long started = System.nanoTime();
        String outcome = "success";
        try {
            return pjp.proceed();
        } catch (Throwable failure) {
            outcome = "error";
            throw failure;
        } finally {
            long elapsedNanos = Math.max(0L, System.nanoTime() - started);
            record(toolName, outcome, elapsedNanos);
        }
    }

    private void record(String toolName, String outcome, long elapsedNanos) {
        long durationMs = elapsedNanos / 1_000_000L;
        String runId = MDC.get("runId");
        try {
            Timer.builder("weft.tool.duration")
                    .description("Wall-clock duration of an @AgentTool method invocation")
                    .publishPercentileHistogram()
                    .tag("tool", toolName)
                    .tag("outcome", outcome)
                    .register(registry)
                    .record(elapsedNanos, TimeUnit.NANOSECONDS);
            Counter.builder("weft.tool.invocations")
                    .description("Invocations of @AgentTool methods")
                    .tag("tool", toolName)
                    .tag("outcome", outcome)
                    .register(registry)
                    .increment();
        } catch (RuntimeException metricsFailure) {
            log.debug("Could not record metrics for tool {}: {}", toolName, metricsFailure.getMessage());
        }
        if ("error".equals(outcome)) {
            log.info("Tool {} failed in {} ms (run={})", toolName, durationMs, runId == null ? "-" : runId);
        } else {
            log.info("Tool {} succeeded in {} ms (run={})", toolName, durationMs, runId == null ? "-" : runId);
        }
    }
}
