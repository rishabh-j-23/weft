package dev.weft.workflow;

/**
 * Declarative reference from a workflow step to a code-registered tool handler.
 * An empty/omitted name defaults to the step key.
 */
public record ToolConfig(String name) {
}
