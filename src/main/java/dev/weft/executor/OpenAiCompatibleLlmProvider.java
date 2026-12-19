package dev.weft.executor;

import com.fasterxml.jackson.databind.JsonNode;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Calls any OpenAI-compatible /chat/completions endpoint using the JDK HttpClient.
 * No vendor SDK is needed, which keeps the runtime small and the provider replaceable.
 */
@Component
@ConditionalOnProperty(prefix = "weft.llm", name = "provider", havingValue = "openai")
public class OpenAiCompatibleLlmProvider implements LlmProvider {

    private final HttpClient http;
    private final WeftProperties properties;
    private final JsonCodec json;
    private final LlmPricing pricing;

    public OpenAiCompatibleLlmProvider(HttpClient http, WeftProperties properties, JsonCodec json, LlmPricing pricing) {
        this.http = http;
        this.properties = properties;
        this.json = json;
        this.pricing = pricing;
    }

    @Override
    public LlmResponse complete(LlmRequest request) {
        WeftProperties.Llm llm = properties.llm();
        if (llm.apiKey() == null || llm.apiKey().isBlank()) {
            throw new LlmException("WEFT_LLM_API_KEY is not configured for provider 'openai'", false);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.model());
        List<Map<String, String>> messages = new ArrayList<>();
        if (request.system() != null && !request.system().isBlank()) {
            messages.add(Map.of("role", "system", "content", request.system()));
        }
        messages.add(Map.of("role", "user", "content", request.prompt()));
        body.put("messages", messages);
        body.put("temperature", request.temperature());
        body.put("max_tokens", request.maxTokens());

        String baseUrl = llm.baseUrl() == null || llm.baseUrl().isBlank()
                ? "https://api.openai.com/v1"
                : llm.baseUrl().replaceAll("/+$", "");
        HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .timeout(Duration.ofSeconds(Math.max(1, llm.timeoutSeconds())))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + llm.apiKey().trim())
                .POST(HttpRequest.BodyPublishers.ofString(json.write(body)))
                .build();

        HttpResponse<String> response;
        try {
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new LlmException("LLM request timed out after " + llm.timeoutSeconds() + "s", true);
        } catch (IOException e) {
            throw new LlmException("LLM request failed: " + e.getClass().getSimpleName(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("LLM request interrupted", true);
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            int code = response.statusCode();
            boolean retryable = code == 408 || code == 409 || code == 429 || code >= 500;
            throw new LlmException("LLM provider returned HTTP " + code + ": " + truncate(response.body(), 240), retryable);
        }

        JsonNode root;
        try {
            root = json.readTree(response.body());
        } catch (IllegalArgumentException e) {
            throw new LlmException("LLM provider returned invalid JSON", true);
        }
        String text = root.path("choices").path(0).path("message").path("content").asText(null);
        if (text == null) {
            throw new LlmException("LLM provider response did not contain choices[0].message.content", true);
        }
        JsonNode usage = root.path("usage");
        int promptTokens = usage.path("prompt_tokens").asInt(0);
        int completionTokens = usage.path("completion_tokens").asInt(0);
        if (promptTokens == 0) {
            promptTokens = LlmPricing.estimateTokens(request.system() + "\n" + request.prompt());
        }
        if (completionTokens == 0) {
            completionTokens = LlmPricing.estimateTokens(text);
        }
        String model = root.path("model").asText(request.model());
        return new LlmResponse(text, model, promptTokens, completionTokens,
                pricing.costMicros(promptTokens, completionTokens));
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
