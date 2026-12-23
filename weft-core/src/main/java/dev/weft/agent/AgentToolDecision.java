package dev.weft.agent;

import java.time.Instant;
import java.util.List;

/**
 * One human vote on a dynamic tool-call approval.
 */
public record AgentToolDecision(
        long id,
        String toolCallId,
        String subject,
        List<String> roles,
        String decision,
        String comment,
        Instant decidedAt) {
}
