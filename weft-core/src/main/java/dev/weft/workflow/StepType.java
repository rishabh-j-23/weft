package dev.weft.workflow;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public enum StepType {
    LLM("llm"),
    HTTP("http"),
    APPROVAL("approval"),
    /**
     * Executes a code-registered {@code StepHandler} (usually a Spring bean method
     * annotated with {@code @AgentTool}). Only the tool reference is persisted in the
     * workflow definition; the Java code stays in the application.
     */
    TOOL("tool"),
    /**
     * Durable bounded tool-calling loop. The model may request registered tools over
     * multiple turns; transcript, tool calls, decisions and usage are persisted so the
     * step survives crashes and parks for per-tool-call human approvals.
     */
    AGENT("agent");

    private final String wire;

    StepType(String wire) {
        this.wire = wire;
    }

    @JsonValue
    public String wire() {
        return wire;
    }

    @JsonCreator
    public static StepType from(String value) {
        if (value == null) {
            return null;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "llm" -> LLM;
            case "http" -> HTTP;
            case "approval" -> APPROVAL;
            case "tool" -> TOOL;
            case "agent" -> AGENT;
            default -> throw new IllegalArgumentException("Unknown step type: " + value);
        };
    }
}
