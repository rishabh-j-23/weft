package dev.weft.tool;

/**
 * Code-backed step body. Implementations are registered under a tool name and
 * dispatched by {@code ToolExecutor}; they should be deterministic per attempt and
 * make any external side effect idempotent (for example with
 * {@link StepContext#idempotencyKey()}).
 */
@FunctionalInterface
public interface StepHandler {

    Object execute(StepContext context) throws Exception;
}
