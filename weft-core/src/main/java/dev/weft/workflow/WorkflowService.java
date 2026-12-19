package dev.weft.workflow;

import dev.weft.api.ApiException;
import dev.weft.common.JsonCodec;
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

    public WorkflowService(WorkflowStore store, WorkflowValidator validator, JsonCodec json) {
        this.store = store;
        this.validator = validator;
        this.json = json;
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
     * Validates and publishes a definition, bumping the workflow version.
     */
    public WorkflowDefinition register(WorkflowDefinition definition) {
        validator.validate(definition);
        return store.upsert(definition).definition();
    }

    /**
     * Publishes a code-defined workflow at startup: leaves the stored row untouched
     * when the definition is identical, and bumps the version when the Java code changed.
     */
    public WorkflowRow registerIfChanged(WorkflowDefinition definition) {
        validator.validate(definition);
        return store.findByName(definition.name())
                .filter(existing -> existing.definition().equals(definition))
                .orElseGet(() -> store.upsert(definition));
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
