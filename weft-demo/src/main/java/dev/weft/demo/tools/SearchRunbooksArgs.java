package dev.weft.demo.tools;

import dev.weft.tool.ToolParam;

public record SearchRunbooksArgs(
        @ToolParam(description = "Service name whose runbooks should be searched", pattern = "[a-z][a-z0-9-]{1,40}") String service) {
}
