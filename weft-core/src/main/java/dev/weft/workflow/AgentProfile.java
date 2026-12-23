package dev.weft.workflow;

import java.time.Instant;

/**
 * A reusable, named {@link AgentConfig} fragment from {@code agent_profiles}. Workflow
 * agent steps reference it with {@code agent.profile}; {@link WorkflowService} merges it
 * with inline fields and snapshots the resolved config at registration.
 */
public record AgentProfile(
        String name,
        String description,
        AgentConfig config,
        int version,
        Instant createdAt,
        Instant updatedAt) {
}
