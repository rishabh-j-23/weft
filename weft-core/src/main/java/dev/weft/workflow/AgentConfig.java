package dev.weft.workflow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Declarative configuration for a durable {@code agent} step: a bounded, resumable
 * tool-calling loop executed by the engine.
 *
 * <p>The agent is not a hidden in-memory Spring AI loop. Every model turn, tool call,
 * approval decision and tool result is persisted, so a worker crash, a rolling deploy,
 * or a multi-hour human approval wait resumes exactly where the run stopped.
 *
 * <ul>
 *   <li>{@code tools} is an explicit allowlist of registered tool names. An empty list
 *       means the model may only answer from the prompt (no tools).</li>
 *   <li>{@code toolApprovals} maps a tool name (or {@code "*"} for any tool) to the same
 *       {@link ApprovalConfig} policy used by approval steps (roles, quorum, separation
 *       of duties, timeout). A denied tool call is fed back to the model as a tool result
 *       instead of failing the run.</li>
 *   <li>{@code outputSchema} is an optional JSON Schema for the final JSON answer. When
 *       set, the final answer must parse as a JSON object that validates against it;
 *       invalid answers are sent back to the model for correction within the turn budget.</li>
 * </ul>
 */
public record AgentConfig(
        String model,
        String system,
        String prompt,
        Double temperature,
        Integer maxTokens,
        List<String> tools,
        Integer maxTurns,
        Integer maxToolCalls,
        Integer maxTotalTokens,
        Long maxCostMicros,
        Integer maxIdenticalToolCalls,
        Boolean expectJson,
        Map<String, Object> outputSchema,
        Map<String, ApprovalConfig> toolApprovals,
        String profile) {

    public static final int DEFAULT_MAX_TURNS = 8;
    public static final int DEFAULT_MAX_TOOL_CALLS = 16;
    public static final int DEFAULT_MAX_IDENTICAL_TOOL_CALLS = 2;

    public AgentConfig {
        tools = tools == null ? null : Collections.unmodifiableList(new ArrayList<>(tools));
        outputSchema = outputSchema == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(outputSchema));
        if (toolApprovals != null) {
            Map<String, ApprovalConfig> copy = new LinkedHashMap<>();
            toolApprovals.forEach((name, policy) -> copy.put(name, policy));
            toolApprovals = Collections.unmodifiableMap(copy);
        }
    }

    public List<String> toolsOrEmpty() {
        return tools == null ? List.of() : tools;
    }

    public Map<String, ApprovalConfig> toolApprovalsOrEmpty() {
        return toolApprovals == null ? Map.of() : toolApprovals;
    }

    public double temperatureOrDefault() {
        return temperature == null ? 0.0 : temperature;
    }

    public int maxTokensOrDefault() {
        return maxTokens == null ? 512 : maxTokens;
    }

    public int maxTurnsOrDefault() {
        return maxTurns == null ? DEFAULT_MAX_TURNS : maxTurns;
    }

    public int maxToolCallsOrDefault() {
        return maxToolCalls == null ? DEFAULT_MAX_TOOL_CALLS : maxToolCalls;
    }

    public int maxIdenticalToolCallsOrDefault() {
        return maxIdenticalToolCalls == null ? DEFAULT_MAX_IDENTICAL_TOOL_CALLS : maxIdenticalToolCalls;
    }

    public boolean expectJsonEffective() {
        return Boolean.TRUE.equals(expectJson) || outputSchema != null;
    }

    /**
     * Resolves {@code inline} on top of a reusable profile: every non-null inline field wins, and
     * null inline fields inherit the profile's value (tools, toolApprovals and outputSchema are
     * replaced as a whole, not merged). The resolved config has {@code profile = null} so it can
     * be snapshotted into a workflow without depending on the profile row later.
     */
    public static AgentConfig merge(AgentConfig inline, AgentConfig base) {
        if (base == null) {
            return inline == null ? null : new AgentConfig(inline.model(), inline.system(), inline.prompt(),
                    inline.temperature(), inline.maxTokens(), inline.tools(), inline.maxTurns(), inline.maxToolCalls(),
                    inline.maxTotalTokens(), inline.maxCostMicros(), inline.maxIdenticalToolCalls(),
                    inline.expectJson(), inline.outputSchema(), inline.toolApprovals(), null);
        }
        if (inline == null) {
            return new AgentConfig(base.model(), base.system(), base.prompt(), base.temperature(), base.maxTokens(),
                    base.tools(), base.maxTurns(), base.maxToolCalls(), base.maxTotalTokens(), base.maxCostMicros(),
                    base.maxIdenticalToolCalls(), base.expectJson(), base.outputSchema(), base.toolApprovals(), null);
        }
        return new AgentConfig(
                inline.model() != null ? inline.model() : base.model(),
                inline.system() != null ? inline.system() : base.system(),
                inline.prompt() != null ? inline.prompt() : base.prompt(),
                inline.temperature() != null ? inline.temperature() : base.temperature(),
                inline.maxTokens() != null ? inline.maxTokens() : base.maxTokens(),
                inline.tools() != null ? inline.tools() : base.tools(),
                inline.maxTurns() != null ? inline.maxTurns() : base.maxTurns(),
                inline.maxToolCalls() != null ? inline.maxToolCalls() : base.maxToolCalls(),
                inline.maxTotalTokens() != null ? inline.maxTotalTokens() : base.maxTotalTokens(),
                inline.maxCostMicros() != null ? inline.maxCostMicros() : base.maxCostMicros(),
                inline.maxIdenticalToolCalls() != null ? inline.maxIdenticalToolCalls() : base.maxIdenticalToolCalls(),
                inline.expectJson() != null ? inline.expectJson() : base.expectJson(),
                inline.outputSchema() != null ? inline.outputSchema() : base.outputSchema(),
                inline.toolApprovals() != null ? inline.toolApprovals() : base.toolApprovals(),
                null);
    }

    /**
     * Returns the approval policy for a tool call: exact tool name first, then the
     * wildcard {@code "*"} policy, or {@code null} when the call needs no approval.
     */
    public ApprovalConfig approvalFor(String toolName) {
        if (toolApprovals == null || toolName == null) {
            return null;
        }
        ApprovalConfig exact = toolApprovals.get(toolName);
        return exact != null ? exact : toolApprovals.get("*");
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private String profile;
        private String model;
        private String system;
        private String prompt;
        private Double temperature;
        private Integer maxTokens;
        private List<String> tools;
        private Integer maxTurns;
        private Integer maxToolCalls;
        private Integer maxTotalTokens;
        private Long maxCostMicros;
        private Integer maxIdenticalToolCalls;
        private Boolean expectJson;
        private Map<String, Object> outputSchema;
        private Map<String, ApprovalConfig> toolApprovals;

        private Builder() {
        }

        /**
         * Reusable {@code agent_profiles} entry merged into this config at workflow registration.
         * Null fields below inherit the profile; set fields override it.
         */
        public Builder profile(String profile) {
            this.profile = profile;
            return this;
        }

        public Builder model(String model) {
            this.model = model;
            return this;
        }

        public Builder system(String system) {
            this.system = system;
            return this;
        }

        public Builder prompt(String prompt) {
            this.prompt = prompt;
            return this;
        }

        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public Builder tools(String... names) {
            this.tools = names == null ? null : new ArrayList<>(List.of(names));
            return this;
        }

        public Builder tools(List<String> names) {
            this.tools = names == null ? null : new ArrayList<>(names);
            return this;
        }

        public Builder addTool(String name) {
            if (name != null) {
                if (this.tools == null) {
                    this.tools = new ArrayList<>();
                }
                this.tools.add(name);
            }
            return this;
        }

        public Builder maxTurns(Integer maxTurns) {
            this.maxTurns = maxTurns;
            return this;
        }

        public Builder maxToolCalls(Integer maxToolCalls) {
            this.maxToolCalls = maxToolCalls;
            return this;
        }

        public Builder maxTotalTokens(Integer maxTotalTokens) {
            this.maxTotalTokens = maxTotalTokens;
            return this;
        }

        public Builder maxCostMicros(Long maxCostMicros) {
            this.maxCostMicros = maxCostMicros;
            return this;
        }

        public Builder maxIdenticalToolCalls(Integer maxIdenticalToolCalls) {
            this.maxIdenticalToolCalls = maxIdenticalToolCalls;
            return this;
        }

        public Builder expectJson(Boolean expectJson) {
            this.expectJson = expectJson;
            return this;
        }

        public Builder outputSchema(Map<String, Object> outputSchema) {
            this.outputSchema = outputSchema == null ? null : new LinkedHashMap<>(outputSchema);
            return this;
        }

        public Builder toolApproval(String toolName, ApprovalConfig policy) {
            if (this.toolApprovals == null) {
                this.toolApprovals = new LinkedHashMap<>();
            }
            this.toolApprovals.put(toolName, policy);
            return this;
        }

        public Builder toolApprovals(Map<String, ApprovalConfig> policies) {
            this.toolApprovals = policies == null ? null : new LinkedHashMap<>(policies);
            return this;
        }

        public AgentConfig build() {
            return new AgentConfig(model, system, prompt, temperature, maxTokens, tools, maxTurns, maxToolCalls,
                    maxTotalTokens, maxCostMicros, maxIdenticalToolCalls, expectJson, outputSchema, toolApprovals,
                    profile);
        }
    }
}
