package dev.weft.demo.tools;

import dev.weft.tool.ToolParam;
import java.math.BigDecimal;

/**
 * Typed argument object for {@code get_order}. The agent's model fills these fields;
 * {@code @ToolParam} contributes docs and constraints to the JSON Schema advertised
 * in the tool definition and enforced by the engine before the tool executes.
 */
public record OrderLookupArgs(
        @ToolParam(description = "Order id, for example ORD-1042", pattern = "ORD-[A-Za-z0-9-]+")
        String orderId,
        @ToolParam(description = "Optional fault injection for demos: none or transient", required = false)
        String fault) {
}
