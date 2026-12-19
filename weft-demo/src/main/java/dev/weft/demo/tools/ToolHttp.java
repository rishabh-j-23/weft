package dev.weft.demo.tools;

import org.springframework.web.client.RestClientResponseException;

/**
 * Shared error translation for the demo's HTTP-backed tools. Transient statuses
 * (408, 425, 429, 5xx) and I/O errors become retryable {@code ToolException}s; other
 * 4xx responses fail fast.
 */
final class ToolHttp {

    private ToolHttp() {
    }

    static boolean isRetryable(int status) {
        return status == 408 || status == 425 || status == 429 || status >= 500;
    }

    static String httpError(String operation, String target, RestClientResponseException e) {
        String body = e.getResponseBodyAsString();
        if (body == null) {
            body = "";
        }
        body = body.replaceAll("[\\r\\n\\t]+", " ").trim();
        if (body.length() > 300) {
            body = body.substring(0, 300) + "...";
        }
        return "HTTP " + e.getStatusCode().value() + " from " + operation + " " + target + ": " + body;
    }

    static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
