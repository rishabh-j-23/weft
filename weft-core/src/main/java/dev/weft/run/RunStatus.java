package dev.weft.run;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public enum RunStatus {
    RUNNING,
    WAITING_APPROVAL,
    SUCCEEDED,
    FAILED;

    @JsonValue
    public String wire() {
        return name();
    }

    @JsonCreator
    public static RunStatus from(String value) {
        if (value == null) {
            return null;
        }
        return RunStatus.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }

    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED;
    }
}
