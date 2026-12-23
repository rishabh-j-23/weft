package dev.weft.demo.tools;

import dev.weft.tool.ToolParam;

public record GetIncidentArgs(
        @ToolParam(description = "Incident id, for example INC-2041", pattern = "INC-[0-9]{4}") String incidentId) {
}
