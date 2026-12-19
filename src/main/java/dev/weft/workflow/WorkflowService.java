package dev.weft.workflow;

import dev.weft.api.ApiException;
import dev.weft.common.JsonCodec;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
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

    public WorkflowDefinition register(WorkflowDefinition definition) {
        validator.validate(definition);
        return store.upsert(definition).definition();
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
