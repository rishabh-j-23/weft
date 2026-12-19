package dev.weft.workflow;

import java.util.Map;

public record HttpConfig(
        String method,
        String url,
        Map<String, String> headers,
        String body,
        Integer timeoutSeconds) {

    public String methodOrDefault() {
        return method == null || method.isBlank() ? "GET" : method.trim().toUpperCase();
    }

    public int timeoutOrDefault() {
        return timeoutSeconds == null ? 10 : timeoutSeconds;
    }

    public Map<String, String> headersOrEmpty() {
        return headers == null ? Map.of() : headers;
    }
}
