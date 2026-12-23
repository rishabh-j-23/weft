package dev.weft.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.executor.LlmException;
import dev.weft.executor.LlmPricing;
import dev.weft.tool.ToolDefinition;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises the OpenAI-compatible tool-calling adapter against a local HTTP stub, so
 * request encoding (tools, assistant tool_calls, tool results) and response parsing
 * (tool_calls, usage fallback, retryable error mapping) are covered without an API key.
 */
class OpenAiCompatibleToolCallingModelTest {

    private final JsonCodec json = new JsonCodec(new ObjectMapper().findAndRegisterModules());
    private HttpServer server;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<Integer> nextStatus = new AtomicReference<>(200);
    private final AtomicReference<String> nextResponse = new AtomicReference<>("{}");

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = nextResponse.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(nextStatus.get(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private WeftProperties properties(String apiKey) {
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        return new WeftProperties(null, null, null,
                new WeftProperties.Llm("openai", baseUrl, apiKey, "gpt-4o-mini", 5, 0.15, 0.60));
    }

    private OpenAiCompatibleToolCallingModel model(String apiKey) {
        WeftProperties properties = properties(apiKey);
        return new OpenAiCompatibleToolCallingModel(HttpClient.newHttpClient(), properties, json,
                new LlmPricing(properties));
    }

    private static ToolDefinition refundTool() {
        return new ToolDefinition("issue_refund_for_order", "Issues a refund",
                Map.of("type", "object", "properties", Map.of("orderId", Map.of("type", "string")),
                        "required", List.of("orderId")),
                true, (context, arguments) -> Map.of());
    }

    @Test
    void sendsNativeToolsAndParsesToolCallsAndUsage() {
        nextResponse.set("""
                {
                  "model": "gpt-4o-mini-2024-07-18",
                  "choices": [{"message": {"role": "assistant", "content": null, "tool_calls": [
                    {"id": "call_abc", "type": "function",
                     "function": {"name": "issue_refund_for_order", "arguments": "{\\"orderId\\":\\"ORD-1042\\",\\"amount\\":199}"}}
                  ]}}],
                  "usage": {"prompt_tokens": 120, "completion_tokens": 18}
                }
                """);

        AgentModelRequest request = new AgentModelRequest("gpt-4o-mini",
                List.of(AgentMessage.system("You are an agent"), AgentMessage.user("Refund ORD-1042")),
                List.of(refundTool()), 0.0, 300);
        AgentModelResponse response = model("test-key").complete(request);

        assertThat(lastAuth.get()).isEqualTo("Bearer test-key");
        Map<String, Object> sent = json.readMap(lastBody.get());
        assertThat(sent).containsEntry("model", "gpt-4o-mini").containsEntry("temperature", 0.0)
                .containsEntry("max_tokens", 300).containsEntry("tool_choice", "auto");
        List<?> messages = (List<?>) sent.get("messages");
        assertThat(messages).hasSize(2);
        assertThat(((Map<?, ?>) messages.get(0)).get("role")).isEqualTo("system");
        List<?> tools = (List<?>) sent.get("tools");
        assertThat(tools).hasSize(1);
        Map<?, ?> function = (Map<?, ?>) ((Map<?, ?>) tools.get(0)).get("function");
        assertThat(function.get("name")).isEqualTo("issue_refund_for_order");
        assertThat(function.get("description")).isEqualTo("Issues a refund");
        assertThat(((Map<?, ?>) function.get("parameters")).containsKey("properties")).isTrue();

        AgentMessage message = response.message();
        assertThat(message.role()).isEqualTo("assistant");
        assertThat(message.toolCalls()).hasSize(1);
        ToolCall call = message.toolCalls().get(0);
        assertThat(call.id()).isEqualTo("call_abc");
        assertThat(call.name()).isEqualTo("issue_refund_for_order");
        assertThat(call.arguments()).containsEntry("orderId", "ORD-1042");
        assertThat(((Number) call.arguments().get("amount")).intValue()).isEqualTo(199);
        assertThat(response.model()).isEqualTo("gpt-4o-mini-2024-07-18");
        assertThat(response.promptTokens()).isEqualTo(120);
        assertThat(response.completionTokens()).isEqualTo(18);
        assertThat(response.costMicros()).isEqualTo(new LlmPricing(properties("test-key")).costMicros(120, 18));
    }

    @Test
    void encodesAssistantToolCallsAndToolMessagesThenParsesFinalAnswerWithEstimatedUsage() {
        nextResponse.set("""
                {"choices": [{"message": {"role": "assistant", "content": "{\\"status\\":\\"issued\\"}"}}]}
                """);
        ToolCall call = new ToolCall("call_1", "issue_refund_for_order", Map.of("orderId", "ORD-1042"));
        AgentModelRequest request = new AgentModelRequest("gpt-4o-mini",
                List.of(AgentMessage.system("s"), AgentMessage.user("u"),
                        AgentMessage.assistantToolCalls("", List.of(call)),
                        AgentMessage.tool("call_1", "issue_refund_for_order", "{\"refundId\":\"RF-1\"}")),
                List.of(refundTool()), 0.2, 250);

        AgentModelResponse response = model("test-key").complete(request);

        Map<String, Object> sent = json.readMap(lastBody.get());
        List<?> messages = (List<?>) sent.get("messages");
        assertThat(messages).hasSize(4);
        Map<?, ?> assistant = (Map<?, ?>) messages.get(2);
        assertThat(assistant.get("role")).isEqualTo("assistant");
        List<?> toolCalls = (List<?>) assistant.get("tool_calls");
        Map<?, ?> encodedCall = (Map<?, ?>) toolCalls.get(0);
        assertThat(encodedCall.get("id")).isEqualTo("call_1");
        assertThat(((Map<?, ?>) encodedCall.get("function")).get("arguments")).isEqualTo("{\"orderId\":\"ORD-1042\"}");
        Map<?, ?> toolMessage = (Map<?, ?>) messages.get(3);
        assertThat(toolMessage.get("role")).isEqualTo("tool");
        assertThat(toolMessage.get("tool_call_id")).isEqualTo("call_1");
        assertThat(toolMessage.get("content")).isEqualTo("{\"refundId\":\"RF-1\"}");

        assertThat(response.message().hasToolCalls()).isFalse();
        assertThat(response.message().content()).isEqualTo("{\"status\":\"issued\"}");
        assertThat(response.model()).isEqualTo("gpt-4o-mini");
        assertThat(response.promptTokens()).isPositive();
        assertThat(response.completionTokens()).isPositive();
        assertThat(response.costMicros()).isPositive();
    }

    @Test
    void mapsServerErrorsToRetryableLlmExceptionsAndRequiresAnApiKey() {
        nextStatus.set(503);
        nextResponse.set("{\"error\":\"overloaded\"}");
        AgentModelRequest request = new AgentModelRequest("gpt-4o-mini", List.of(AgentMessage.user("hi")),
                List.of(), 0.0, 50);

        assertThatThrownBy(() -> model("test-key").complete(request))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("HTTP 503")
                .satisfies(e -> assertThat(((LlmException) e).retryable()).isTrue());

        nextStatus.set(400);
        nextResponse.set("{\"error\":\"bad request\"}");
        assertThatThrownBy(() -> model("test-key").complete(request))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("HTTP 400")
                .satisfies(e -> assertThat(((LlmException) e).retryable()).isFalse());

        assertThatThrownBy(() -> model("").complete(request))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("WEFT_LLM_API_KEY")
                .satisfies(e -> assertThat(((LlmException) e).retryable()).isFalse());
    }
}
