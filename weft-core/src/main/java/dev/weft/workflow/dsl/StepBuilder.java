package dev.weft.workflow.dsl;

import dev.weft.workflow.ApprovalConfig;
import dev.weft.workflow.HttpConfig;
import dev.weft.workflow.LlmConfig;
import dev.weft.workflow.RetryPolicy;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import dev.weft.workflow.ToolConfig;
import java.util.Map;
import java.util.Objects;

/**
 * Fluent builder for one workflow step. A step has exactly one action
 * ({@code llm}, {@code http}, {@code approval}, or {@code tool}) plus optional
 * {@link #name(String) label}, {@link #when(String) condition}, and
 * {@link #retry(RetryPolicy) retry policy}.
 *
 * <p>Configuration blocks that belong to different step types are rejected when the
 * builder is used, and {@link #build()} refuses a step with no action.
 */
public final class StepBuilder {

    private final String key;
    private String name;
    private String when;
    private RetryPolicy retry;
    private StepType type;
    private LlmConfig llm;
    private HttpConfig http;
    private ApprovalConfig approval;
    private ToolConfig tool;

    public StepBuilder(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    public StepBuilder name(String name) {
        this.name = name;
        return this;
    }

    /**
     * Guard evaluated against the run context before the step is queued.
     */
    public StepBuilder when(String condition) {
        this.when = condition;
        return this;
    }

    public StepBuilder retry(RetryPolicy policy) {
        this.retry = policy;
        return this;
    }

    public StepBuilder retry(int maxAttempts, long initialDelayMs, double multiplier, long maxDelayMs) {
        return retry(new RetryPolicy(maxAttempts, initialDelayMs, multiplier, maxDelayMs));
    }

    /* ------------------------------------------------------------------ llm */

    public StepBuilder llm(LlmConfig config) {
        claim(StepType.LLM);
        this.llm = Objects.requireNonNull(config, "llm config");
        return this;
    }

    public StepBuilder llm(String system, String prompt) {
        return llm(new LlmConfig(null, system, prompt, null, null, null));
    }

    public StepBuilder llm(String model, String system, String prompt, Double temperature, Integer maxTokens,
                           Boolean expectJson) {
        return llm(new LlmConfig(model, system, prompt, temperature, maxTokens, expectJson));
    }

    /**
     * LLM step that must answer with a JSON object (defaults: provider model, temperature 0, 512 tokens).
     */
    public StepBuilder llmJson(String system, String prompt) {
        return llm(new LlmConfig(null, system, prompt, 0.0, 512, true));
    }

    /* ----------------------------------------------------------------- http */

    public StepBuilder http(HttpConfig config) {
        claim(StepType.HTTP);
        this.http = Objects.requireNonNull(config, "http config");
        return this;
    }

    public StepBuilder http(String method, String url) {
        return http(new HttpConfig(method, url, null, null, null));
    }

    public StepBuilder http(String method, String url, Map<String, String> headers, String body,
                            Integer timeoutSeconds) {
        return http(new HttpConfig(method, url, headers, body, timeoutSeconds));
    }

    /* ------------------------------------------------------------- approval */

    public StepBuilder approval(ApprovalConfig config) {
        claim(StepType.APPROVAL);
        this.approval = Objects.requireNonNull(config, "approval config");
        return this;
    }

    public StepBuilder approval(String description) {
        return approval(new ApprovalConfig(description, null));
    }

    public StepBuilder approval(String description, Integer timeoutSeconds) {
        return approval(new ApprovalConfig(description, timeoutSeconds));
    }

    /* ----------------------------------------------------------------- tool */

    /**
     * Tool step backed by a code-registered handler (for example a
     * {@code @AgentTool}-annotated Spring bean method).
     */
    public StepBuilder tool(String toolName) {
        return tool(new ToolConfig(toolName));
    }

    public StepBuilder tool(ToolConfig config) {
        claim(StepType.TOOL);
        this.tool = Objects.requireNonNull(config, "tool config");
        return this;
    }

    public StepDefinition build() {
        if (type == null) {
            throw new IllegalStateException("Step '" + key
                    + "' needs one of llm(...), http(...), approval(...), or tool(...)");
        }
        return new StepDefinition(key, name, type, when, retry, llm, http, approval, tool);
    }

    private void claim(StepType next) {
        if (type != null && type != next) {
            throw new IllegalStateException("Step '" + key + "' is already configured as a " + type.wire()
                    + " step; cannot configure it as " + next.wire());
        }
        type = next;
    }
}
