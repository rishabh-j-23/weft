package dev.weft.agent;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * One durable model-requested tool call, including its stable idempotency key,
 * lifecycle status and (for approval-gated tools) the human decision metadata.
 */
public record AgentToolCall(
        UUID stepRunId,
        String toolCallId,
        int sequence,
        String idempotencyKey,
        String toolName,
        Map<String, Object> arguments,
        String status,
        Object result,
        String error,
        String approvalPrompt,
        Instant approvalExpiresAt,
        String approvedBy,
        Instant decidedAt,
        Instant startedAt,
        Instant finishedAt,
        Long durationMs,
        Instant createdAt,
        Instant updatedAt) {

    public static final String NEW = "NEW";
    public static final String AWAITING_APPROVAL = "AWAITING_APPROVAL";
    public static final String APPROVED = "APPROVED";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String DENIED = "DENIED";
    public static final String EXPIRED = "EXPIRED";

    public AgentToolCall {
        arguments = arguments == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
    }

    public boolean terminal() {
        return SUCCEEDED.equals(status) || FAILED.equals(status) || DENIED.equals(status) || EXPIRED.equals(status);
    }
}
