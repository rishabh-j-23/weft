package dev.weft.workflow;

import java.util.List;

public record WorkflowDefinition(String name, String description, List<StepDefinition> steps) {

    public WorkflowDefinition {
        description = description == null ? "" : description;
        steps = steps == null ? List.of() : List.copyOf(steps);
    }
}
