package dev.weft.demo.tools;

import dev.weft.tool.ToolParam;

public record GetDeploysArgs(
        @ToolParam(description = "Service name, for example checkout-api", pattern = "[a-z][a-z0-9-]{1,40}") String service) {
}
