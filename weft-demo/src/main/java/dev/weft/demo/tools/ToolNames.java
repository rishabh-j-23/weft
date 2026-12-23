package dev.weft.demo.tools;

/**
 * Tool names shared by the workflow definitions and the {@code @AgentTool}
 * annotations, so a rename cannot leave one side behind.
 */
public final class ToolNames {

    public static final String LOOKUP_ORDER = "lookup_order";
    public static final String ISSUE_REFUND = "issue_refund";

    /** Typed tools used by the durable support-agent workflow. */
    public static final String GET_ORDER = "get_order";
    public static final String ISSUE_REFUND_FOR_ORDER = "issue_refund_for_order";

    private ToolNames() {
    }
}
