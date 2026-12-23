package dev.weft.tool;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A registered tool: its name, description, JSON Schema for arguments and the code
 * that executes it. Context-only {@link StepHandler}s are adapted with an empty
 * argument schema, which keeps existing tool steps and run-input tools working.
 */
public record ToolDefinition(
        String name,
        String description,
        Map<String, Object> inputSchema,
        boolean typedArguments,
        ToolInvoker invoker) {

    public ToolDefinition {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(invoker, "invoker");
        description = description == null ? "" : description;
        inputSchema = inputSchema == null ? Map.of("type", "object")
                : Collections.unmodifiableMap(new LinkedHashMap<>(inputSchema));
    }

    public Object invoke(StepContext context, Map<String, Object> arguments) throws Exception {
        return invoker.invoke(context, arguments == null ? Map.of() : arguments);
    }

    /**
     * Context-only view used by the classic {@code tool} step executor.
     */
    public StepHandler asContextHandler() {
        return context -> invoke(context, Map.of());
    }

    @FunctionalInterface
    public interface ToolInvoker {
        Object invoke(StepContext context, Map<String, Object> arguments) throws Exception;
    }
}
