package dev.weft.workflow;

import dev.weft.api.ApiException;
import dev.weft.common.JsonCodec;
import java.util.ArrayList;
import java.util.List;

/**
 * Registers and looks up workflow definitions. Definition rows are versioned; every
 * run snapshots the definition it started with, so publishing a new version never
 * changes in-flight runs.
 */
public class WorkflowService {

    private final WorkflowStore store;
    private final WorkflowValidator validator;
    private final JsonCodec json;
    private final AgentProfileStore profiles;

    /**
     * Backwards-compatible constructor without agent profiles; a workflow using
     * {@code agent.profile} then fails with a clear configuration error.
     */
    public WorkflowService(WorkflowStore store, WorkflowValidator validator, JsonCodec json) {
        this(store, validator, json, null);
    }

    public WorkflowService(WorkflowStore store, WorkflowValidator validator, JsonCodec json,
                           AgentProfileStore profiles) {
        this.store = store;
        this.validator = validator;
        this.json = json;
        this.profiles = profiles;
    }

    public WorkflowDefinition registerFromJson(String rawJson) {
        WorkflowDefinition definition;
        try {
            definition = json.readDefinitionStrict(rawJson);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_WORKFLOW", e.getMessage());
        }
        return register(definition);
    }

    /**
     * Validates and publishes a definition, bumping the workflow version. Agent steps
     * that reference a reusable profile are resolved first; the stored definition carries
     * the merged concrete config, so later profile edits do not affect it.
     */
    public WorkflowDefinition register(WorkflowDefinition definition) {
        WorkflowDefinition resolved = resolveProfiles(definition);
        validator.validate(resolved);
        return store.upsert(resolved).definition();
    }

    /**
     * Publishes a code-defined workflow at startup: leaves the stored row untouched
     * when the definition is identical, and bumps the version when the Java code changed.
     */
    public WorkflowRow registerIfChanged(WorkflowDefinition definition) {
        WorkflowDefinition resolved = resolveProfiles(definition);
        validator.validate(resolved);
        return store.findByName(resolved.name())
                .filter(existing -> existing.definition().equals(resolved))
                .orElseGet(() -> store.upsert(resolved));
    }

    /**
     * Replaces every agent step that names an {@code agent_profiles} entry with the merged
     * concrete {@link AgentConfig}: non-null inline fields win, null fields inherit from the
     * profile, and the resolved config has {@code profile = null}.
     */
    private WorkflowDefinition resolveProfiles(WorkflowDefinition definition) {
        if (definition == null || definition.steps() == null) {
            return definition;
        }
        List<StepDefinition> steps = new ArrayList<>(definition.steps().size());
        boolean changed = false;
        for (StepDefinition step : definition.steps()) {
            if (step != null && step.type() == StepType.AGENT && step.agent() != null
                    && step.agent().profile() != null && !step.agent().profile().isBlank()) {
                String name = step.agent().profile().trim();
                if (profiles == null) {
                    throw ApiException.badRequest("AGENT_PROFILE_UNAVAILABLE",
                            "Step '" + step.key() + "' references agent profile '" + name
                                    + "' but agent profile storage is not configured");
                }
                AgentProfile profile = profiles.findByName(name)
                        .orElseThrow(() -> ApiException.badRequest("UNKNOWN_AGENT_PROFILE",
                                "Step '" + step.key() + "' references unknown agent profile '" + name + "'"));
                AgentConfig merged = AgentConfig.merge(step.agent(), profile.config());
                steps.add(new StepDefinition(step.key(), step.name(), step.type(), step.when(), step.retry(),
                        step.llm(), step.http(), step.approval(), step.tool(), merged));
                changed = true;
            } else {
                steps.add(step);
            }
        }
        return changed ? new WorkflowDefinition(definition.name(), definition.description(), steps) : definition;
    }

    public WorkflowRow registerIfAbsent(WorkflowDefinition definition) {
        return store.findByName(definition.name()).orElseGet(() -> {
            register(definition);
            return store.findByName(definition.name()).orElseThrow();
        });
    }

    public List<WorkflowDefinition> list() {
        return store.findAll().stream().map(WorkflowRow::definition).toList();
    }

    public WorkflowRow get(String name) {
        return store.findByName(name)
                .orElseThrow(() -> ApiException.notFound("WORKFLOW_NOT_FOUND", "No workflow named '" + name + "'"));
    }
}
