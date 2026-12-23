package dev.weft.demo.tools;

import dev.weft.tool.ToolParam;

public record QueryLogsArgs(
        @ToolParam(description = "Incident id whose service logs should be inspected", pattern = "INC-[0-9]{4}") String incidentId) {
}
