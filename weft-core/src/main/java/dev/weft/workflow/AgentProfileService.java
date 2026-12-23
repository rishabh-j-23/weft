package dev.weft.workflow;

import dev.weft.api.ApiException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Validation and CRUD for reusable {@link AgentProfile}s. A profile may omit {@code prompt}
 * (the workflow step supplies it) and any other field (inline step fields override), but
 * every provided field goes through the same {@link WorkflowValidator} rules as an agent
 * step, including registered tool names and approval policies.
 */
public class AgentProfileService {

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{1,63}");
    private static final String VALIDATION_PROMPT = "profile validation placeholder";

    private final AgentProfileStore store;
    private final WorkflowValidator validator;

    public AgentProfileService(AgentProfileStore store, WorkflowValidator validator) {
        this.store = store;
        this.validator = validator;
    }

    public List<AgentProfile> list() {
        return store.findAll();
    }

    public AgentProfile get(String name) {
        return store.findByName(normalise(name))
                .orElseThrow(() -> ApiException.notFound("AGENT_PROFILE_NOT_FOUND",
                        "No agent profile named '" + name + "'"));
    }

    public AgentProfile save(String name, String description, AgentConfig config) {
        String key = normalise(name);
        if (!NAME.matcher(key).matches()) {
            throw ApiException.badRequest("INVALID_AGENT_PROFILE",
                    "Agent profile name must match " + NAME.pattern());
        }
        if (description != null && description.length() > 500) {
            throw ApiException.badRequest("INVALID_AGENT_PROFILE",
                    "Agent profile description must be at most 500 characters");
        }
        if (config == null) {
            throw ApiException.badRequest("INVALID_AGENT_PROFILE", "Agent profile config is required");
        }
        String prompt = config.prompt() == null || config.prompt().isBlank() ? VALIDATION_PROMPT : config.prompt();
        AgentConfig candidate = AgentConfig.merge(AgentConfig.builder().prompt(prompt).build(), config);
        try {
            validator.validate(new WorkflowDefinition("profile-validation", "", List.of(
                    new StepDefinition("resolve", null, StepType.AGENT, null, null, null, null, null, null, candidate))));
        } catch (ApiException e) {
            throw ApiException.badRequest("INVALID_AGENT_PROFILE",
                    "Agent profile '" + key + "' is invalid: " + e.getMessage());
        }
        return store.upsert(key, description == null ? "" : description.trim(), config);
    }

    public void delete(String name) {
        if (!store.delete(normalise(name))) {
            throw ApiException.notFound("AGENT_PROFILE_NOT_FOUND", "No agent profile named '" + name + "'");
        }
    }

    private static String normalise(String name) {
        return name == null ? "" : name.trim();
    }
}
