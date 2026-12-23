package dev.weft.tool;

import dev.weft.common.JsonCodec;
import dev.weft.engine.Advancer;
import dev.weft.engine.StepResult;
import dev.weft.workflow.StepDefinition;
import java.util.Map;

/**
 * Runs a tool by looking up its registered definition, timing the invocation, and
 * normalising the return value into plain JSON values. Classic tool steps call
 * {@link #execute(StepDefinition, StepContext)}; agent steps call
 * {@link #executeTool(String, Map, StepContext)} with model-supplied arguments.
 */
public class ToolExecutor {

    private final ToolRegistry registry;
    private final JsonCodec json;

    public ToolExecutor(ToolRegistry registry, JsonCodec json) {
        this.registry = registry;
        this.json = json;
    }

    public StepResult execute(StepDefinition definition, StepContext context) {
        return executeTool(definition.effectiveToolName(), Map.of(), context);
    }

    public StepResult executeTool(String toolName, Map<String, Object> arguments, StepContext context) {
        ToolDefinition definition = registry.findDefinition(toolName)
                .orElseThrow(() -> new ToolException("No tool handler registered for '" + toolName + "'", false));

        long started = System.nanoTime();
        Object raw;
        try {
            raw = definition.invoke(context, arguments == null ? Map.of() : arguments);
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
