package dev.weft.demo.tools;

import dev.weft.tool.ToolParam;

public record CheckServiceHealthArgs(
        @ToolParam(description = "Service name to verify after remediation", pattern = "[a-z][a-z0-9-]{1,40}") String service) {
}
