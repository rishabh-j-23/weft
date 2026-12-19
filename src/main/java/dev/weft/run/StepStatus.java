package dev.weft.run;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public enum StepStatus {
    QUEUED,
    RUNNING,
    RETRY_SCHEDULED,
    WAITING_APPROVAL,
    SUCCEEDED,
    FAILED,
    SKIPPED;

    @JsonValue
    public String wire() {
        return name();
    }

    @JsonCreator
    public static StepStatus from(String value) {
        if (value == null) {
            return null;
        }
        return StepStatus.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
