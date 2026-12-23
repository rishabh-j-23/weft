package dev.weft.web;

import dev.weft.tool.ToolDefinition;
import dev.weft.tool.ToolRegistry;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Live catalog of registered tools for the operations dashboard: name, description,
 * whether the tool takes typed arguments, and the JSON Schema the model sees. Used by
 * the workflow builder to offer valid tool names and argument schemas; it exposes
 * no handler code or credentials.
 */
@RestController
@RequestMapping("/api/tools")
public class ToolController {

    public record ToolView(String name, String description, boolean typedArguments, Map<String, Object> inputSchema) {
    }

    private final ToolRegistry tools;

    public ToolController(ToolRegistry tools) {
        this.tools = tools;
    }

    @GetMapping
    public List<ToolView> list() {
        return tools.definitions().values().stream()
                .map(ToolController::view)
                .toList();
    }

    private static ToolView view(ToolDefinition definition) {
        return new ToolView(definition.name(), definition.description(), definition.typedArguments(),
                definition.inputSchema());
    }
}
