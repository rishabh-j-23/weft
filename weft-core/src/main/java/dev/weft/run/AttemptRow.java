package dev.weft.run;

import java.time.Instant;
import java.util.UUID;

public record AttemptRow(
        long id,
        UUID stepRunId,
        int attempt,
        String status,
        String error,
        Instant startedAt,
        Instant finishedAt) {
}
