package dev.weft.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolDefinition;
import dev.weft.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class AgentToolScannerTest {

    @Test
    void registersAnnotatedMethodsUsingMethodNameWhenNameIsBlank() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(ValidTools.class)) {
            ToolRegistry registry = context.getBean(ToolRegistry.class);
            assertThat(registry.names()).containsExactly("alphaTool", "ping");
            assertThat(registry.find("ping").orElseThrow().execute(null)).isEqualTo("pong");
            assertThat(registry.find("alphaTool").orElseThrow().execute(null)).isEqualTo("alpha");
        }
    }

    @Test
    void registersTypedAgentToolsWithGeneratedSchemaAndConvertsArguments() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(TypedToolsConfig.class)) {
            ToolRegistry registry = context.getBean(ToolRegistry.class);
            ToolDefinition definition = registry.findDefinition("lookup").orElseThrow();
            assertThat(definition.typedArguments()).isTrue();
            assertThat(definition.description()).isEqualTo("Lookup by id");
            assertThat(definition.inputSchema().get("required")).isEqualTo(java.util.List.of("orderId"));
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> properties = (java.util.Map<String, Object>) definition.inputSchema().get("properties");
            assertThat(properties).containsKeys("orderId", "verbose");

            dev.weft.tool.StepContext ctx = new dev.weft.tool.StepContext(
                    new dev.weft.common.JsonCodec(new com.fasterxml.jackson.databind.ObjectMapper()),
                    java.util.UUID.randomUUID(), "typed-flow", 1, "typed-step", 1,
                    java.util.Map.of(), java.util.Map.of(), "http://localhost");
            Object result = definition.invoke(ctx, java.util.Map.of("orderId", "ORD-1042", "verbose", true));
            assertThat(result).isEqualTo("ORD-1042/true/ctx=typed-step");
            assertThat(definition.invoke(null, java.util.Map.of("orderId", "ORD-9"))).isEqualTo("ORD-9/false/ctx=null");
        }
    }

    @Test
    void rejectsMethodsWithoutASingleStepContextParameter() {
        assertThatThrownBy(() -> new AnnotationConfigApplicationContext(BadSignatureTools.class))
                .hasStackTraceContaining("must accept exactly one parameter of type " + StepContext.class.getName());
        assertThatCode(() -> new AnnotationConfigApplicationContext(ValidTools.class)).doesNotThrowAnyException();
    }

    @Test
    void rejectsNonPublicOrFinalMethodsThatSpringAopCannotProxy() {
        assertThatThrownBy(() -> new AnnotationConfigApplicationContext(PrivateTool.class))
                .hasStackTraceContaining("must be public, non-static and non-final");
        assertThatThrownBy(() -> new AnnotationConfigApplicationContext(FinalTool.class))
                .hasStackTraceContaining("must be public, non-static and non-final");
    }

    @Test
    void rejectsDuplicateToolNamesAcrossBeans() {
        assertThatThrownBy(() -> new AnnotationConfigApplicationContext(DuplicateTools.class))
                .hasStackTraceContaining("Tool 'same' is already registered");
    }

    @Configuration(proxyBeanMethods = false)
    static class ValidTools {
        @Bean
        ToolRegistry toolRegistry() {
            return new ToolRegistry();
        }

        @Bean
        AgentToolScanner agentToolScanner(ToolRegistry registry) {
            return new AgentToolScanner(registry);
        }

        @Bean
        Tools tools() {
            return new Tools();
        }
    }

    static class Tools {
        @AgentTool
        public String ping(StepContext context) {
            return "pong";
        }

        @AgentTool(name = "alphaTool", description = "named explicitly")
        public String someMethod(StepContext context) {
            return "alpha";
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class BadSignatureTools {
        @Bean
        ToolRegistry toolRegistry() {
            return new ToolRegistry();
        }

        @Bean
        AgentToolScanner agentToolScanner(ToolRegistry registry) {
            return new AgentToolScanner(registry);
        }

        @Bean
        BadSignatureTool badSignatureTool() {
            return new BadSignatureTool();
        }
    }

    public record LookupRequest(@dev.weft.tool.ToolParam(description = "Order id") String orderId,
                                @dev.weft.tool.ToolParam(description = "Verbose", required = false) Boolean verbose) {
    }

    static class TypedToolBean {
        @AgentTool(name = "lookup", description = "Lookup by id")
        public String lookup(LookupRequest request, StepContext context) {
            return request.orderId() + "/" + Boolean.TRUE.equals(request.verbose()) + "/ctx="
                    + (context == null ? "null" : "typed-step");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TypedToolsConfig {
        @Bean
        ToolRegistry toolRegistry() {
            return new ToolRegistry();
        }

        @Bean
        AgentToolScanner agentToolScanner(ToolRegistry registry) {
            return new AgentToolScanner(registry);
        }

        @Bean
        TypedToolBean typedToolBean() {
            return new TypedToolBean();
        }
    }

    static class BadSignatureTool {
        @AgentTool
        public String oops() {
            return "no context parameter";
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PrivateTool {
        @Bean
        ToolRegistry toolRegistry() {
            return new ToolRegistry();
        }

        @Bean
        AgentToolScanner agentToolScanner(ToolRegistry registry) {
            return new AgentToolScanner(registry);
        }

        @Bean
        PrivateToolBean privateToolBean() {
            return new PrivateToolBean();
        }
    }

    static class PrivateToolBean {
        @AgentTool
        private String hidden(StepContext context) {
            return "hidden";
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class FinalTool {
        @Bean
        ToolRegistry toolRegistry() {
            return new ToolRegistry();
        }

        @Bean
        AgentToolScanner agentToolScanner(ToolRegistry registry) {
            return new AgentToolScanner(registry);
        }

        @Bean
        FinalToolBean finalToolBean() {
            return new FinalToolBean();
        }
    }

    static class FinalToolBean {
        @AgentTool
        public final String sealed(StepContext context) {
            return "sealed";
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DuplicateTools {
        @Bean
        ToolRegistry toolRegistry() {
            return new ToolRegistry();
        }

        @Bean
        AgentToolScanner agentToolScanner(ToolRegistry registry) {
            return new AgentToolScanner(registry);
        }

        @Bean
        FirstTool firstTool() {
            return new FirstTool();
        }

        @Bean
        SecondTool secondTool() {
            return new SecondTool();
        }
    }

    static class FirstTool {
        @AgentTool(name = "same")
        public String a(StepContext context) {
            return "a";
        }
    }

    static class SecondTool {
        @AgentTool(name = "same")
        public String b(StepContext context) {
            return "b";
        }
    }
}
