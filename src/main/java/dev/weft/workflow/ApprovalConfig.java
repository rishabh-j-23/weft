package dev.weft.workflow;

public record ApprovalConfig(String description, Integer timeoutSeconds) {

    public int timeoutOrDefault() {
        return timeoutSeconds == null ? 3600 : timeoutSeconds;
    }
}
