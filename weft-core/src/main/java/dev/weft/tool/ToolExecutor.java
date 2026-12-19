package dev.weft.tool;

import dev.weft.common.JsonCodec;
import dev.weft.engine.Advancer;
import dev.weft.engine.StepResult;
import dev.weft.workflow.StepDefinition;

/**
 * Runs a {@code TOOL} step by looking up its handler in the {@link ToolRegistry},
 * timing the invocation, and normalising the return value into plain JSON values.
 */
public class ToolExecutor {

    private final ToolRegistry registry;
    private final JsonCodec json;

    public ToolExecutor(ToolRegistry registry, JsonCodec json) {
        this.registry = registry;
        this.json = json;
    }

    public StepResult execute(StepDefinition definition, StepContext context) {
        String toolName = definition.effectiveToolName();
        StepHandler handler = registry.find(toolName)
                .orElseThrow(() -> new ToolException("No tool handler registered for '" + toolName + "'", false));

        long started = System.nanoTime();
        Object raw;
        try {
            raw = handler.execute(context);
        } catch (ToolException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ToolException("Tool '" + toolName + "' was interrupted", true, e);
        } catch (Exception e) {
            // A tool that wants retries must say so explicitly with ToolException.
            throw new ToolException("Tool '" + toolName + "' failed: " + Advancer.rootMessage(e), false, e);
        }
        long durationMs = (System.nanoTime() - started) / 1_000_000L;

        Object output;
        try {
            output = json.normalize(raw);
        } catch (IllegalArgumentException e) {
            throw new ToolException("Tool '" + toolName + "' returned a non-serialisable value: "
                    + e.getMessage(), false, e);
        }
        return StepResult.of(output, durationMs);
    }
}
