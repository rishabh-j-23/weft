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

    /** Typed tools used by the durable incident-response agent workflow. */
    public static final String GET_INCIDENT = "get_incident";
    public static final String QUERY_LOGS = "query_logs";
    public static final String GET_RECENT_DEPLOYS = "get_recent_deploys";
    public static final String SEARCH_RUNBOOKS = "search_runbooks";
    public static final String CHECK_SERVICE_HEALTH = "check_service_health";
    public static final String ROLLBACK_DEPLOYMENT = "rollback_deployment";

    private ToolNames() {
    }
}
