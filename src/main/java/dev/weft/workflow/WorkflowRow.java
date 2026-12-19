package dev.weft.workflow;

import java.time.Instant;
import java.util.UUID;

public record WorkflowRow(
        UUID id,
        String name,
        String description,
        WorkflowDefinition definition,
        int version,
        Instant createdAt,
        Instant updatedAt) {
}
