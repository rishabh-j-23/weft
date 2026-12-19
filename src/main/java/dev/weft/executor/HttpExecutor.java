package dev.weft.executor;

import dev.weft.common.JsonCodec;
import dev.weft.engine.Expressions;
import dev.weft.engine.StepResult;
import dev.weft.workflow.HttpConfig;
import dev.weft.workflow.StepDefinition;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Executes an HTTP tool step. Only transient failures are marked retryable:
 * timeouts, connection errors, 408, 425, 429, and 5xx. Other 4xx responses are
 * configuration or business errors and fail fast.
 */
@Component
public class HttpExecutor {

    private final HttpClient client;
    private final Expressions expressions;
    private final JsonCodec json;

    public HttpExecutor(HttpClient client, Expressions expressions, JsonCodec json) {
        this.client = client;
        this.expressions = expressions;
        this.json = json;
    }

    public StepResult execute(StepDefinition definition, Map<String, Object> root) {
        HttpConfig config = definition.http();
        String method = config.methodOrDefault();
        String url;
        String body;
        Map<String, String> headers = new LinkedHashMap<>();
        try {
            url = expressions.render(config.url(), root);
            body = config.body() == null ? null : expressions.render(config.body(), root);
            for (Map.Entry<String, String> header : config.headersOrEmpty().entrySet()) {
                headers.put(header.getKey(), expressions.render(header.getValue(), root));
            }
        } catch (RuntimeException e) {
            throw new HttpStepException("Unable to render HTTP request: " + oneLine(e.getMessage(), 240), false);
        }

        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new HttpStepException("Invalid rendered URL: " + oneLine(url, 160), false);
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(config.timeoutOrDefault()));
        try {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                builder.header(header.getKey(), header.getValue());
            }
            if (body != null) {
                if (headers.keySet().stream().noneMatch(name -> name.equalsIgnoreCase("Content-Type"))) {
                    builder.header("Content-Type", "application/json");
                }
                builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
        } catch (IllegalArgumentException e) {
            throw new HttpStepException("Invalid HTTP request: " + oneLine(e.getMessage(), 240), false);
        }

        long started = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new HttpStepException("HTTP " + method + " " + pathOf(uri) + " timed out after "
                    + config.timeoutOrDefault() + "s", true);
        } catch (IOException e) {
            throw new HttpStepException("HTTP " + method + " " + pathOf(uri) + " failed: "
                    + oneLine(e.getMessage(), 200), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HttpStepException("HTTP " + method + " " + pathOf(uri) + " was interrupted", true);
        }

        long durationMs = (System.nanoTime() - started) / 1_000_000L;
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            boolean retryable = status == 408 || status == 425 || status == 429 || status >= 500;
            throw new HttpStepException("HTTP " + status + " from " + method + " " + pathOf(uri) + ": "
                    + oneLine(response.body(), 300), retryable);
        }

        String responseBody = response.body();
        Object output;
        if (responseBody == null || responseBody.isBlank()) {
            output = Map.of("status", status);
        } else {
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            String cleaned = responseBody.trim();
            Optional<Object> parsed = contentType.contains("json") || cleaned.startsWith("{") || cleaned.startsWith("[")
                    ? json.tryParseJson(cleaned)
                    : Optional.empty();
            output = parsed.orElse(cleaned);
        }
        return StepResult.of(output, durationMs);
    }

    private static String pathOf(URI uri) {
        String path = uri.getRawPath();
        return path == null || path.isBlank() ? "/" : path;
    }

    private static String oneLine(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("[\\r\\n\\t]+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }
}
