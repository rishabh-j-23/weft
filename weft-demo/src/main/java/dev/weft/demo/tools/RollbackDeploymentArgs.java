package dev.weft.demo.tools;

import dev.weft.tool.ToolParam;

public record RollbackDeploymentArgs(
        @ToolParam(description = "Incident id being mitigated", pattern = "INC-[0-9]{4}") String incidentId,
        @ToolParam(description = "Service to roll back, for example checkout-api", pattern = "[a-z][a-z0-9-]{1,40}") String service,
        @ToolParam(description = "Last known healthy version to restore", pattern = "[0-9A-Za-z._-]{1,40}") String targetVersion,
        @ToolParam(description = "Short reason for the rollback", required = false, maxLength = 200) String reason) {
}
