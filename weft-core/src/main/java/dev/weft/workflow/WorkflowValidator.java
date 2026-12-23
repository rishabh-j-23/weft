package dev.weft.workflow;

import dev.weft.api.ApiException;
import dev.weft.engine.Expressions;
import dev.weft.tool.ToolRegistry;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates workflow definitions at registration time (fail fast), before a broken
 * definition can ever be snapshotted into a run. Tool steps are also checked against
 * the live {@link ToolRegistry}, so a workflow cannot reference a handler that does
 * not exist in the running application.
 */
public class WorkflowValidator {

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{1,63}");
    private static final Pattern KEY = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,39}");
    private static final Pattern HEADER = Pattern.compile("[A-Za-z0-9-]{1,64}");
    private static final Pattern APPROVAL_ROLE = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,47}");
    private static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,63}");
    private static final Pattern PROFILE_NAME = Pattern.compile("[a-z0-9][a-z0-9-]{1,63}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");

    private final Expressions expressions;
    /** Null means "do not check tool existence" (pure definition validation, e.g. unit tests). */
    private final ToolRegistry tools;

    public WorkflowValidator(Expressions expressions) {
        this(expressions, null);
    }

    public WorkflowValidator(Expressions expressions, ToolRegistry tools) {
        this.expressions = expressions;
        this.tools = tools;
    }

    public void validate(WorkflowDefinition definition) {
        if (definition == null) {
            fail("Workflow definition is required");
        }
        if (definition.name() == null || !NAME.matcher(definition.name()).matches()) {
            fail("workflow name must match " + NAME.pattern());
        }
        if (definition.description().length() > 500) {
            fail("description must be at most 500 characters");
        }
        if (definition.steps().isEmpty()) {
            fail("a workflow needs at least one step");
        }
        if (definition.steps().size() > 50) {
            fail("a workflow can have at most 50 steps");
        }
        Set<String> seen = new HashSet<>();
        int index = 0;
        for (StepDefinition step : definition.steps()) {
            String where = "step[" + index + "]";
            if (step == null) {
                fail(where + " is null");
            }
            if (step.key() == null || !KEY.matcher(step.key()).matches()) {
                fail(where + ".key must start with a letter and contain only letters, digits, or underscore (max 40)");
            }
            where = "step '" + step.key() + "'";
            if (!seen.add(step.key())) {
                fail("duplicate step key: " + step.key());
            }
            if (step.type() == null) {
                fail(where + " is missing a type (llm, http, approval, tool, or agent)");
            }
            validateCondition(step.when(), where + ".when");
            validateRetry(step.effectiveRetry(), where + ".retry");
            validateLayout(step, where);
            switch (step.type()) {
                case LLM -> validateLlm(step, where);
                case HTTP -> validateHttp(step, where);
                case APPROVAL -> validateApproval(step, where);
                case TOOL -> validateTool(step, where);
                case AGENT -> validateAgent(step, where);
            }
            index++;
        }
    }

    private void validateLayout(StepDefinition step, String where) {
        if (step.type() != StepType.LLM && step.llm() != null) {
            fail(where + ".llm is only valid for an llm step");
        }
        if (step.type() != StepType.HTTP && step.http() != null) {
            fail(where + ".http is only valid for an http step");
        }
        if (step.type() != StepType.APPROVAL && step.approval() != null) {
            fail(where + ".approval is only valid for an approval step");
        }
        if (step.type() != StepType.TOOL && step.tool() != null) {
            fail(where + ".tool is only valid for a tool step");
        }
        if (step.type() != StepType.AGENT && step.agent() != null) {
            fail(where + ".agent is only valid for an agent step");
        }
    }

    private void validateCondition(String condition, String where) {
        if (condition != null && !condition.isBlank()) {
            try {
                expressions.validateExpression(condition, where);
            } catch (IllegalArgumentException e) {
                fail(e.getMessage());
            }
        }
    }

    private void validateRetry(RetryPolicy retry, String where) {
        if (retry.attempts() < 1 || retry.attempts() > 10) {
            fail(where + ".maxAttempts must be between 1 and 10");
        }
        if (retry.initial() < 0 || retry.initial() > 60_000) {
            fail(where + ".initialDelayMs must be between 0 and 60000");
        }
        if (retry.factor() < 1.0 || retry.factor() > 10.0) {
            fail(where + ".multiplier must be between 1.0 and 10.0");
        }
        if (retry.maxDelay() < 0 || retry.maxDelay() > 300_000) {
            fail(where + ".maxDelayMs must be between 0 and 300000");
        }
    }

    private void validateLlm(StepDefinition step, String where) {
        LlmConfig llm = step.llm();
        if (llm == null) {
            fail(where + ".llm configuration is required for an llm step");
        }
        if (llm.prompt() == null || llm.prompt().isBlank()) {
            fail(where + ".llm.prompt is required");
        }
        if (llm.temperature() != null && (llm.temperature() < 0 || llm.temperature() > 2)) {
            fail(where + ".llm.temperature must be between 0 and 2");
        }
        if (llm.maxTokens() != null && (llm.maxTokens() < 1 || llm.maxTokens() > 16_384)) {
            fail(where + ".llm.maxTokens must be between 1 and 16384");
        }
        validateTemplate(llm.system(), where + ".llm.system");
        validateTemplate(llm.prompt(), where + ".llm.prompt");
    }

    private void validateHttp(StepDefinition step, String where) {
        HttpConfig http = step.http();
        if (http == null) {
            fail(where + ".http configuration is required for an http step");
        }
        if (http.url() == null || http.url().isBlank()) {
            fail(where + ".http.url is required");
        }
        String url = http.url().trim();
        boolean templatedScheme = url.startsWith("{{");
        if (!templatedScheme && !url.startsWith("http://") && !url.startsWith("https://")) {
            fail(where + ".http.url must start with http://, https://, or a {{ expression }}");
        }
        if (!templatedScheme) {
            try {
                java.net.URI uri = java.net.URI.create(url.replaceAll("\\{\\{.*?}}", "placeholder"));
                if (uri.getHost() == null) {
                    fail(where + ".http.url must contain a host");
                }
            } catch (IllegalArgumentException e) {
                fail(where + ".http.url is not a valid URL: " + e.getMessage());
            }
        }
        if (!METHODS.contains(http.methodOrDefault())) {
            fail(where + ".http.method must be one of " + METHODS);
        }
        if (http.timeoutOrDefault() < 1 || http.timeoutOrDefault() > 30) {
            fail(where + ".http.timeoutSeconds must be between 1 and 30");
        }
        for (Map.Entry<String, String> header : http.headersOrEmpty().entrySet()) {
            if (header.getKey() == null || !HEADER.matcher(header.getKey()).matches()) {
                fail(where + ".http.headers contains an invalid header name: " + header.getKey());
            }
            validateTemplate(header.getValue(), where + ".http.headers." + header.getKey());
        }
        validateTemplate(http.url(), where + ".http.url");
        validateTemplate(http.body(), where + ".http.body");
    }

    private void validateApproval(StepDefinition step, String where) {
        validateApprovalPolicy(step.approval(), where + ".approval");
    }

    /**
     * Shared validation for step-level approvals and dynamic per-tool-call approval
     * policies. {@code label} is the dotted path used in error messages, e.g.
     * {@code step 'gate'.approval} or {@code step 'resolve'.agent.toolApprovals[issue_refund]}.
     */
    private void validateApprovalPolicy(ApprovalConfig approval, String label) {
        int timeout = approval == null ? 3600 : approval.timeoutOrDefault();
        if (timeout < 1 || timeout > 2_592_000) {
            fail(label + ".timeoutSeconds must be between 1 and 2592000");
        }
        if (approval == null) {
            return;
        }
        validateTemplate(approval.description(), label + ".description");
        var roles = approval.approverRolesOrEmpty();
        if (roles.size() > 10) {
            fail(label + ".approverRoles can list at most 10 roles");
        }
        Set<String> seenRoles = new HashSet<>();
        for (String role : roles) {
            if (role == null || !APPROVAL_ROLE.matcher(role.trim()).matches()) {
                fail(label + ".approverRoles contains an invalid role name: " + role);
            }
            if (!seenRoles.add(role.trim().toUpperCase(java.util.Locale.ROOT))) {
                fail(label + ".approverRoles lists role '" + role.trim() + "' more than once");
            }
        }
        int required = approval.effectiveRequiredApprovals();
        if (required < 1 || required > 10) {
            fail(label + ".requiredApprovals must be between 1 and 10");
        }
    }

    private void validateAgent(StepDefinition step, String where) {
        AgentConfig agent = step.agent();
        if (agent == null) {
            fail(where + ".agent configuration is required for an agent step");
        }
        if (agent.profile() != null
                && (agent.profile().isBlank() || !PROFILE_NAME.matcher(agent.profile().trim()).matches())) {
            fail(where + ".agent.profile must match " + PROFILE_NAME.pattern());
        }
        if (agent.prompt() == null || agent.prompt().isBlank()) {
            fail(where + ".agent.prompt is required");
        }
        if (agent.temperature() != null && (agent.temperature() < 0 || agent.temperature() > 2)) {
            fail(where + ".agent.temperature must be between 0 and 2");
        }
        if (agent.maxTokens() != null && (agent.maxTokens() < 1 || agent.maxTokens() > 16_384)) {
            fail(where + ".agent.maxTokens must be between 1 and 16384");
        }
        validateTemplate(agent.system(), where + ".agent.system");
        validateTemplate(agent.prompt(), where + ".agent.prompt");

        List<String> allowedTools = agent.toolsOrEmpty();
        if (allowedTools.size() > 24) {
            fail(where + ".agent.tools can list at most 24 tools");
        }
        Set<String> seenTools = new HashSet<>();
        for (String tool : allowedTools) {
            if (tool == null || !TOOL_NAME.matcher(tool).matches()) {
                fail(where + ".agent.tools contains an invalid tool name: " + tool);
            }
            if (!seenTools.add(tool)) {
                fail(where + ".agent.tools lists tool '" + tool + "' more than once");
            }
            if (tools != null && !tools.contains(tool)) {
                String available = tools.names().isEmpty() ? "none" : String.join(", ", tools.names());
                fail(where + ".agent references unknown tool '" + tool + "' (registered tools: " + available + ")");
            }
        }

        if (agent.maxTurns() != null && (agent.maxTurns() < 1 || agent.maxTurns() > 32)) {
            fail(where + ".agent.maxTurns must be between 1 and 32");
        }
        if (agent.maxToolCalls() != null && (agent.maxToolCalls() < 0 || agent.maxToolCalls() > 128)) {
            fail(where + ".agent.maxToolCalls must be between 0 and 128");
        }
        if (agent.maxTotalTokens() != null && agent.maxTotalTokens() < 1) {
            fail(where + ".agent.maxTotalTokens must be at least 1");
        }
        if (agent.maxCostMicros() != null && agent.maxCostMicros() < 0) {
            fail(where + ".agent.maxCostMicros must not be negative");
        }
        if (agent.maxIdenticalToolCalls() != null
                && (agent.maxIdenticalToolCalls() < 1 || agent.maxIdenticalToolCalls() > 10)) {
            fail(where + ".agent.maxIdenticalToolCalls must be between 1 and 10");
        }

        Map<String, Object> outputSchema = agent.outputSchema();
        if (outputSchema != null) {
            if (outputSchema.isEmpty()) {
                fail(where + ".agent.outputSchema must not be empty");
            }
            Object schemaType = outputSchema.get("type");
            if (schemaType != null && !"object".equals(schemaType)) {
                fail(where + ".agent.outputSchema must describe a JSON object (type: object)");
            }
        }

        for (Map.Entry<String, ApprovalConfig> entry : agent.toolApprovalsOrEmpty().entrySet()) {
            String tool = entry.getKey();
            if (tool == null || !(tool.equals("*") || TOOL_NAME.matcher(tool).matches())) {
                fail(where + ".agent.toolApprovals contains an invalid tool key: " + tool);
            }
            if (!tool.equals("*") && !seenTools.contains(tool)) {
                fail(where + ".agent.toolApprovals references tool '" + tool + "' which is not in agent.tools");
            }
            validateApprovalPolicy(entry.getValue(),
                    where + ".agent.toolApprovals[" + tool + "]");
        }
    }

    private void validateTool(StepDefinition step, String where) {
        if (step.tool() == null) {
            fail(where + ".tool configuration is required for a tool step");
        }
        String handlerName = step.effectiveToolName();
        if (handlerName == null || !TOOL_NAME.matcher(handlerName).matches()) {
            fail(where + ".tool.name must start with a letter and contain only letters, digits, '_', '.', or '-' (max 64)");
        }
        if (tools != null && !tools.contains(handlerName)) {
            String available = tools.names().isEmpty() ? "none" : String.join(", ", tools.names());
            fail(where + " references unknown tool '" + handlerName + "' (registered tools: " + available + ")");
        }
    }

    private void validateTemplate(String template, String where) {
        try {
            expressions.validateTemplate(template, where);
        } catch (IllegalArgumentException e) {
            fail(e.getMessage());
        }
    }

    private void fail(String message) {
        throw ApiException.badRequest("INVALID_WORKFLOW", message);
    }
}
