package dev.weft.run;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record EventRow(
        long id,
        UUID runId,
        int seq,
        String type,
        Map<String, Object> payload,
        Instant createdAt) {
}
