package dev.weft.agent;

import com.fasterxml.jackson.databind.JsonNode;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.executor.LlmException;
import dev.weft.executor.LlmPricing;
import dev.weft.tool.ToolDefinition;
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

/**
 * OpenAI-compatible {@code /chat/completions} adapter with native function/tool calling.
 * One call = one model turn; the engine owns the durable loop around it.
 */
public class OpenAiCompatibleToolCallingModel implements ToolCallingModel {

    private final HttpClient http;
    private final WeftProperties properties;
    private final JsonCodec json;
    private final LlmPricing pricing;

    public OpenAiCompatibleToolCallingModel(HttpClient http, WeftProperties properties, JsonCodec json,
                                            LlmPricing pricing) {
        this.http = http;
        this.properties = properties;
        this.json = json;
        this.pricing = pricing;
    }

    @Override
    public AgentModelResponse complete(AgentModelRequest request) {
        WeftProperties.Llm llm = properties.llm();
        if (llm.apiKey() == null || llm.apiKey().isBlank()) {
            throw new LlmException("WEFT_LLM_API_KEY is not configured for provider 'openai'", false);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.model());
        body.put("messages", encodeMessages(request.messages()));
        if (!request.tools().isEmpty()) {
            body.put("tools", encodeTools(request.tools()));
            body.put("tool_choice", "auto");
        }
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
            throw new LlmException("Agent model request timed out after " + llm.timeoutSeconds() + "s", true);
        } catch (IOException e) {
            throw new LlmException("Agent model request failed: " + e.getClass().getSimpleName(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("Agent model request interrupted", true);
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            int code = response.statusCode();
            boolean retryable = code == 408 || code == 409 || code == 429 || code >= 500;
            throw new LlmException("Agent model returned HTTP " + code + ": " + truncate(response.body(), 240), retryable);
        }

        JsonNode root;
        try {
            root = json.readTree(response.body());
        } catch (IllegalArgumentException e) {
            throw new LlmException("Agent model returned invalid JSON", true);
        }
        JsonNode choice = root.path("choices").path(0).path("message");
        if (choice.isMissingNode()) {
            throw new LlmException("Agent model response did not contain choices[0].message", true);
        }
        String content = choice.path("content").isNull() ? "" : choice.path("content").asText("");
        List<ToolCall> calls = new ArrayList<>();
        JsonNode toolCalls = choice.path("tool_calls");
        if (toolCalls.isArray()) {
            int index = 0;
            for (JsonNode call : toolCalls) {
                String id = call.path("id").asText("");
                if (id.isBlank()) {
                    id = "call-" + index;
                }
                JsonNode function = call.path("function");
                String name = function.path("name").asText("");
                Map<String, Object> arguments = parseArguments(function.path("arguments"));
                calls.add(new ToolCall(id, name, arguments));
                index++;
            }
        }
        if (content.isBlank() && calls.isEmpty()) {
            throw new LlmException("Agent model response had neither content nor tool_calls", true);
        }
        AgentMessage message = calls.isEmpty() ? AgentMessage.assistant(content)
                : AgentMessage.assistantToolCalls(content, calls);
        JsonNode usage = root.path("usage");
        int promptTokens = usage.path("prompt_tokens").asInt(0);
        int completionTokens = usage.path("completion_tokens").asInt(0);
        if (promptTokens == 0) {
            promptTokens = LlmPricing.estimateTokens(json.write(body));
        }
        if (completionTokens == 0) {
            completionTokens = LlmPricing.estimateTokens(json.write(message));
        }
        String model = root.path("model").asText(request.model());
        return new AgentModelResponse(message, model, promptTokens, completionTokens,
                pricing.costMicros(promptTokens, completionTokens));
    }

    private List<Map<String, Object>> encodeMessages(List<AgentMessage> messages) {
        List<Map<String, Object>> encoded = new ArrayList<>();
        for (AgentMessage message : messages) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("role", message.role());
            switch (message.role()) {
                case "assistant" -> {
                    if (message.hasToolCalls()) {
                        entry.put("content", message.content().isBlank() ? null : message.content());
                        List<Map<String, Object>> calls = new ArrayList<>();
                        for (ToolCall call : message.toolCalls()) {
                            Map<String, Object> fn = new LinkedHashMap<>();
                            fn.put("name", call.name());
                            fn.put("arguments", json.write(call.arguments()));
                            Map<String, Object> encodedCall = new LinkedHashMap<>();
                            encodedCall.put("id", call.id());
                            encodedCall.put("type", "function");
                            encodedCall.put("function", fn);
                            calls.add(encodedCall);
                        }
                        entry.put("tool_calls", calls);
                    } else {
                        entry.put("content", message.content());
                    }
                }
                case "tool" -> {
                    entry.put("tool_call_id", message.toolCallId());
                    entry.put("content", message.content());
                }
                default -> entry.put("content", message.content());
            }
            encoded.add(entry);
        }
        return encoded;
    }

    private List<Map<String, Object>> encodeTools(List<ToolDefinition> tools) {
        List<Map<String, Object>> encoded = new ArrayList<>();
        for (ToolDefinition tool : tools) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", tool.name());
            fn.put("description", tool.description());
            fn.put("parameters", tool.inputSchema());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("type", "function");
            entry.put("function", fn);
            encoded.add(entry);
        }
        return encoded;
    }

    private Map<String, Object> parseArguments(JsonNode argumentsNode) {
        JsonNode node = argumentsNode;
        if (node.isTextual()) {
            String text = node.asText();
            if (text == null || text.isBlank()) {
                return Map.of();
            }
            try {
                node = json.readTree(text);
            } catch (IllegalArgumentException e) {
                return Map.of("_raw", text);
            }
        }
        if (node.isObject()) {
            return json.convertMap(node);
        }
        return Map.of();
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
