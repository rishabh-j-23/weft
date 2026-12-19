package dev.weft.aop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.autoconfigure.AgentToolScanner;
import dev.weft.autoconfigure.WeftAopAutoConfiguration;
import dev.weft.common.JsonCodec;
import dev.weft.tool.AgentTool;
import dev.weft.tool.StepContext;
import dev.weft.tool.ToolException;
import dev.weft.tool.ToolRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies the AOP half of the tool feature: registry invocations go through the
 * Spring proxy, the aspect records Micrometer metrics, failures keep their
 * retryability, and disabling AOP still lets tools run (just without instrumentation).
 */
class AgentToolAopTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WeftAopAutoConfiguration.class))
            .withUserConfiguration(TestTools.class);

    private final StepContext stepContext = new StepContext(new JsonCodec(new ObjectMapper()),
            UUID.fromString("11111111-2222-3333-4444-555555555555"), "test-flow", 1, "greet", 1,
            Map.of("name", "Aarav"), Map.of(), "http://localhost:8088");

    @Test
    void registersToolsThroughTheProxyAndRecordsInvocationAndDurationMetrics() {
        runner.run(app -> {
            assertThat(app).hasNotFailed();
            assertThat(app).hasSingleBean(AgentToolAspect.class);
            ToolRegistry registry = app.getBean(ToolRegistry.class);
            assertThat(registry.names()).containsExactly("fail", "greet");
            MeterRegistry meters = app.getBean(MeterRegistry.class);

            assertThat(registry.find("greet").orElseThrow().execute(stepContext)).isEqualTo("hello Aarav");

            assertThat(meters.find("weft.tool.invocations").tag("tool", "greet").tag("outcome", "success")
                    .counter().count()).isEqualTo(1.0);
            assertThat(meters.find("weft.tool.duration").tag("tool", "greet").tag("outcome", "success")
                    .timer().count()).isEqualTo(1);
            assertThat(meters.find("weft.tool.duration").tag("tool", "greet").tag("outcome", "success")
                    .timer().totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(0.0);
        });
    }

    @Test
    void failingToolsAreCountedAsErrorsAndKeepTheirRetryability() {
        runner.run(app -> {
            ToolRegistry registry = app.getBean(ToolRegistry.class);
            MeterRegistry meters = app.getBean(MeterRegistry.class);

            assertThatThrownBy(() -> registry.find("fail").orElseThrow().execute(stepContext))
                    .isInstanceOf(ToolException.class)
                    .hasMessage("boom")
                    .satisfies(e -> assertThat(((ToolException) e).retryable()).isTrue());

            assertThat(meters.find("weft.tool.invocations").tag("tool", "fail").tag("outcome", "error")
                    .counter().count()).isEqualTo(1.0);
            assertThat(meters.find("weft.tool.duration").tag("tool", "fail").tag("outcome", "error")
                    .timer().count()).isEqualTo(1);
            assertThat(meters.find("weft.tool.invocations").tag("tool", "fail").tag("outcome", "success")
                    .counter()).isNull();
        });
    }

    @Test
    void disablingAopStillRunsToolsButSkipsInstrumentation() {
        runner.withPropertyValues("weft.aop.enabled=false").run(app -> {
            assertThat(app).doesNotHaveBean(AgentToolAspect.class);
            ToolRegistry registry = app.getBean(ToolRegistry.class);
            assertThat(registry.find("greet").orElseThrow().execute(stepContext)).isEqualTo("hello Aarav");
            MeterRegistry meters = app.getBean(MeterRegistry.class);
            assertThat(meters.find("weft.tool.invocations").counter()).isNull();
            assertThat(meters.find("weft.tool.duration").timer()).isNull();
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class TestTools {

        @Bean
        ToolRegistry toolRegistry() {
            return new ToolRegistry();
        }

        @Bean
        AgentToolScanner agentToolScanner(ToolRegistry registry) {
            return new AgentToolScanner(registry);
        }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        DemoTools demoTools() {
            return new DemoTools();
        }
    }

    static class DemoTools {

        @AgentTool(name = "greet", description = "greets a customer")
        public String greet(StepContext context) {
            return "hello " + context.input("name", String.class);
        }

        @AgentTool(name = "fail", description = "always fails")
        public String fail(StepContext context) {
            throw new ToolException("boom", true);
        }
    }
}
