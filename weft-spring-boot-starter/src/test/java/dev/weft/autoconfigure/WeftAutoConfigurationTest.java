package dev.weft.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.agent.AgentLoopExecutor;
import dev.weft.agent.AgentPersistenceService;
import dev.weft.agent.AgentStateStore;
import dev.weft.agent.AgentToolCallStore;
import dev.weft.agent.AgentToolDecisionStore;
import dev.weft.agent.MockAgentModel;
import dev.weft.agent.OpenAiCompatibleToolCallingModel;
import dev.weft.agent.ToolCallingModel;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.engine.Advancer;
import dev.weft.engine.StepLifecycleService;
import dev.weft.engine.WeftMetrics;
import dev.weft.engine.WorkerLoop;
import dev.weft.executor.LlmExecutor;
import dev.weft.executor.LlmProvider;
import dev.weft.executor.LlmResponse;
import dev.weft.executor.MockLlmProvider;
import dev.weft.executor.OpenAiCompatibleLlmProvider;
import dev.weft.run.ApprovalDecisionStore;
import dev.weft.run.ApprovalService;
import dev.weft.run.RunService;
import dev.weft.run.RunStore;
import dev.weft.run.StepStore;
import dev.weft.tool.StepHandler;
import dev.weft.tool.ToolExecutor;
import dev.weft.tool.ToolRegistry;
import dev.weft.workflow.AgentProfileService;
import dev.weft.workflow.AgentProfileStore;
import dev.weft.workflow.StepDefinition;
import dev.weft.workflow.StepType;
import dev.weft.workflow.ToolConfig;
import dev.weft.workflow.WorkflowDefinition;
import dev.weft.workflow.WorkflowService;
import dev.weft.workflow.WorkflowValidator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Verifies the core auto-configuration: every engine bean can be created from a
 * plain Spring context (no component scanning of weft packages), defaults bind,
 * providers switch on {@code weft.llm.provider}, and user-defined beans replace
 * auto-configured ones. {@code weft.worker.enabled=false} keeps the scheduled worker
 * from polling the mocked JdbcClient while still registering every bean.
 */
class WeftAutoConfigurationTest {

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(WeftAutoConfiguration.class))
                .withPropertyValues("weft.worker.enabled=false")
                .withBean(JdbcClient.class, () -> mock(JdbcClient.class))
                .withBean(TransactionTemplate.class, () -> mock(TransactionTemplate.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new);
    }

    @Test
    void registersAllEngineBeansAndBindsPropertyDefaults() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(Advancer.class);
            assertThat(context).hasSingleBean(StepLifecycleService.class);
            assertThat(context).hasSingleBean(RunService.class);
            assertThat(context).hasSingleBean(ApprovalService.class);
            assertThat(context).hasSingleBean(RunStore.class);
            assertThat(context).hasSingleBean(StepStore.class);
            assertThat(context).hasSingleBean(ApprovalDecisionStore.class);
            assertThat(context).hasSingleBean(WeftMetrics.class);
            // Zero-event counters are registered up front so dashboards render 0, not "No data".
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            assertThat(registry.find("weft.steps.stale_completions").counter()).isNotNull()
                    .extracting(c -> c.count()).isEqualTo(0.0);
            assertThat(registry.find("weft.steps.attempts").tag("type", "tool").tag("outcome", "lease_expired")
                    .counter()).isNotNull().extracting(Counter::count).isEqualTo(0.0);
            assertThat(registry.find("weft.steps.retries").tag("type", "http").tag("reason", "error")
                    .counter()).isNotNull().extracting(Counter::count).isEqualTo(0.0);
            assertThat(registry.find("weft.approvals.decisions").tag("decision", "expired")
                    .counter()).isNotNull().extracting(Counter::count).isEqualTo(0.0);
            assertThat(registry.find("weft.approvals.votes").tag("decision", "approve")
                    .counter()).isNotNull().extracting(Counter::count).isEqualTo(0.0);
            assertThat(registry.find("weft.steps.manual_retries").tag("type", "tool")
                    .counter()).isNotNull().extracting(Counter::count).isEqualTo(0.0);
            assertThat(context).hasSingleBean(WorkflowService.class);
            assertThat(context).hasSingleBean(AgentProfileStore.class);
            assertThat(context).hasSingleBean(AgentProfileService.class);
            assertThat(context).hasSingleBean(WorkflowValidator.class);
            assertThat(context).hasSingleBean(WorkflowRegistrar.class);
            assertThat(context).hasSingleBean(ToolRegistry.class);
            assertThat(context).hasSingleBean(ToolExecutor.class);
            assertThat(context).hasSingleBean(AgentToolScanner.class);
            assertThat(context).hasSingleBean(AgentStateStore.class);
            assertThat(context).hasSingleBean(AgentToolCallStore.class);
            assertThat(context).hasSingleBean(AgentToolDecisionStore.class);
            assertThat(context).hasSingleBean(AgentPersistenceService.class);
            assertThat(context).hasSingleBean(AgentLoopExecutor.class);
            assertThat(registry.find("weft.agent.turns").tag("outcome", "tools")
                    .counter()).isNotNull().extracting(Counter::count).isEqualTo(0.0);
            assertThat(registry.find("weft.agent.tool.approvals").tag("outcome", "requested")
                    .counter()).isNotNull().extracting(Counter::count).isEqualTo(0.0);
            assertThat(context).hasSingleBean(LlmExecutor.class);
            assertThat(context).hasSingleBean(WorkerLoop.class);
            assertThat(context).hasSingleBean(Clock.class);

            // Provider selection defaults to the offline deterministic mock.
            assertThat(context).hasSingleBean(MockLlmProvider.class);
            assertThat(context).doesNotHaveBean(OpenAiCompatibleLlmProvider.class);
            assertThat(context).hasSingleBean(LlmProvider.class);
            assertThat(context).hasSingleBean(MockAgentModel.class);
            assertThat(context).doesNotHaveBean(OpenAiCompatibleToolCallingModel.class);
            assertThat(context).hasSingleBean(ToolCallingModel.class);

            WeftProperties properties = context.getBean(WeftProperties.class);
            assertThat(properties.apiKey()).isEmpty();
            assertThat(properties.apiKeyConfigured()).isFalse();
            assertThat(properties.baseUrl()).isEqualTo("http://localhost:8088");
            // Explicitly set to false; every other worker field keeps its bound default.
            assertThat(properties.worker().enabled()).isFalse();
            assertThat(properties.worker().concurrency()).isEqualTo(8);
            assertThat(properties.worker().pollIntervalMs()).isEqualTo(100);
            assertThat(properties.worker().leaseDurationMs()).isEqualTo(10_000);
            assertThat(properties.worker().heartbeatIntervalMs()).isEqualTo(2_000);
            assertThat(properties.worker().reaperIntervalMs()).isEqualTo(2_000);
            assertThat(properties.llm().provider()).isEqualTo("mock");
            assertThat(properties.llm().defaultModel()).isEqualTo("gpt-4o-mini");
            assertThat(properties.llm().timeoutSeconds()).isEqualTo(30);
        });
    }

    @Test
    void selectsTheOpenAiCompatibleProviderWhenConfigured() {
        runner().withPropertyValues("weft.llm.provider=openai", "weft.llm.api-key=test-key")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(OpenAiCompatibleLlmProvider.class);
                    assertThat(context).doesNotHaveBean(MockLlmProvider.class);
                    assertThat(context).hasSingleBean(LlmProvider.class);
                    assertThat(context).hasSingleBean(OpenAiCompatibleToolCallingModel.class);
                    assertThat(context).doesNotHaveBean(MockAgentModel.class);
                    assertThat(context).hasSingleBean(ToolCallingModel.class);
                });
    }

    @Test
    void aUserDefinedLlmProviderReplacesBothBuiltInProviders() {
        AtomicReference<LlmProvider> custom = new AtomicReference<>();
        runner().withPropertyValues("weft.llm.provider=openai")
                .withBean(LlmProvider.class, () -> {
                    LlmProvider provider = request -> new LlmResponse("{\"ok\":true}", "custom/model", 1, 1, 0L);
                    custom.set(provider);
                    return provider;
                })
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(MockLlmProvider.class);
                    assertThat(context).doesNotHaveBean(OpenAiCompatibleLlmProvider.class);
                    assertThat(context.getBean(LlmProvider.class)).isSameAs(custom.get());
                });
    }

    @Test
    void userBeansOverrideAutoConfiguredInfrastructureAndRegistry() {
        Clock fixed = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);
        ObjectMapper mapper = new ObjectMapper();
        JsonCodec codec = new JsonCodec(mapper);
        ToolRegistry tools = new ToolRegistry();
        StepHandler echo = context -> "ok";
        tools.register("echo", echo);

        runner().withBean(Clock.class, () -> fixed)
                .withBean(JsonCodec.class, () -> codec)
                .withBean(ToolRegistry.class, () -> tools)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(Clock.class)).isSameAs(fixed);
                    assertThat(context.getBean(JsonCodec.class)).isSameAs(codec);
                    assertThat(context).hasSingleBean(ToolRegistry.class);
                    assertThat(context.getBean(ToolRegistry.class)).isSameAs(tools);

                    // The auto-configured validator sees the user's registry, so a tool
                    // step referencing the user's handler validates at registration time.
                    StepDefinition step = new StepDefinition("call", null, StepType.TOOL, null, null,
                            null, null, null, new ToolConfig("echo"));
                    WorkflowDefinition definition = new WorkflowDefinition("echo-flow", "", List.of(step));
                    assertThatCode(() -> context.getBean(WorkflowValidator.class).validate(definition))
                            .doesNotThrowAnyException();
                });
    }

    @Test
    void startsInAPlainAppWithoutAnyMeterRegistryBean() {
        // A consuming app with no actuator/exporter on the classpath has no MeterRegistry bean.
        // The starter must still start and use its in-process SimpleMeterRegistry fallback.
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(WeftAutoConfiguration.class))
                .withPropertyValues("weft.worker.enabled=false")
                .withBean(JdbcClient.class, () -> mock(JdbcClient.class))
                .withBean(TransactionTemplate.class, () -> mock(TransactionTemplate.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(WeftMetrics.class);
                    assertThat(context).hasSingleBean(WorkerLoop.class);
                    assertThat(context).doesNotHaveBean(MeterRegistry.class);
                });
    }

    @Test
    void disablingWeftRegistersNothing() {
        runner().withPropertyValues("weft.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ToolRegistry.class);
            assertThat(context).doesNotHaveBean(AgentToolScanner.class);
            assertThat(context).doesNotHaveBean(WorkflowService.class);
            assertThat(context).doesNotHaveBean(WorkflowRegistrar.class);
            assertThat(context).doesNotHaveBean(RunService.class);
            assertThat(context).doesNotHaveBean(StepLifecycleService.class);
            assertThat(context).doesNotHaveBean(WorkerLoop.class);
            assertThat(context).doesNotHaveBean(MockLlmProvider.class);
            // User/infrastructure beans supplied by this test runner are untouched.
            assertThat(context).hasSingleBean(JdbcClient.class);
        });
    }
}
