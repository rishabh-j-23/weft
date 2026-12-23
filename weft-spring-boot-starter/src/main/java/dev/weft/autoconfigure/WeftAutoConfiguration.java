package dev.weft.autoconfigure;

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
import dev.weft.engine.Expressions;
import dev.weft.engine.StepLifecycleService;
import dev.weft.engine.WeftMetrics;
import dev.weft.engine.WorkerLoop;
import dev.weft.executor.HttpExecutor;
import dev.weft.executor.LlmExecutor;
import dev.weft.executor.LlmPricing;
import dev.weft.executor.LlmProvider;
import dev.weft.executor.MockLlmProvider;
import dev.weft.executor.OpenAiCompatibleLlmProvider;
import dev.weft.run.ApprovalDecisionStore;
import dev.weft.run.ApprovalService;
import dev.weft.run.AttemptStore;
import dev.weft.run.EventStore;
import dev.weft.run.RunService;
import dev.weft.run.RunStore;
import dev.weft.run.RunViewFactory;
import dev.weft.run.StepStore;
import dev.weft.tool.ToolExecutor;
import dev.weft.tool.ToolRegistry;
import dev.weft.workflow.AgentProfileService;
import dev.weft.workflow.AgentProfileStore;
import dev.weft.workflow.WorkflowService;
import dev.weft.workflow.WorkflowStore;
import dev.weft.workflow.WorkflowValidator;
import dev.weft.workflow.dsl.Workflow;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Core weft auto-configuration. Every bean is registered here (not through component
 * scanning) and backs off via {@link ConditionalOnMissingBean}, so an application can
 * override any piece - clock, executors, HTTP client, tool registry, LLM provider, or
 * whole services - with its own bean.
 *
 * <p>Scheduling is enabled here for the worker loop's poll/heartbeat/reaper methods.
 * The loop exists even when {@code weft.worker.enabled=false}; its scheduled methods
 * return immediately in that case, which lets tests and approval-only deployments
 * disable execution without removing beans.
 */
@AutoConfiguration(before = TaskSchedulingAutoConfiguration.class)
@ConditionalOnClass({JdbcClient.class, PlatformTransactionManager.class, MeterRegistry.class})
@ConditionalOnProperty(prefix = "weft", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(WeftProperties.class)
@EnableScheduling
public class WeftAutoConfiguration {

    /* ----------------------------------------------------------- infrastructure */

    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock weftClock() {
        return Clock.systemUTC();
    }

    /**
     * Step execution uses virtual threads: steps are I/O-bound (LLM, HTTP, and tool
     * calls), so there is no reason to pay for a platform thread per in-flight step.
     */
    @Bean(name = "stepExecutor", destroyMethod = "close")
    @ConditionalOnMissingBean(name = "stepExecutor")
    public ExecutorService stepExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Bean
    @ConditionalOnMissingBean(HttpClient.class)
    public HttpClient weftHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    @Bean
    @ConditionalOnMissingBean(TaskScheduler.class)
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("weft-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        return scheduler;
    }

    @Bean
    @ConditionalOnMissingBean(JsonCodec.class)
    public JsonCodec weftJsonCodec(ObjectProvider<com.fasterxml.jackson.databind.ObjectMapper> mapper) {
        return new JsonCodec(mapper.getIfAvailable(() -> new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules()));
    }

    @Bean
    @ConditionalOnMissingBean(Expressions.class)
    public Expressions weftExpressions(JsonCodec json) {
        return new Expressions(json);
    }

    /* -------------------------------------------------------------------- tools */

    @Bean
    @ConditionalOnMissingBean(ToolRegistry.class)
    public ToolRegistry weftToolRegistry() {
        return new ToolRegistry();
    }

    @Bean
    @ConditionalOnMissingBean(ToolExecutor.class)
    public ToolExecutor weftToolExecutor(ToolRegistry tools, JsonCodec json) {
        return new ToolExecutor(tools, json);
    }

    @Bean
    @ConditionalOnMissingBean(AgentToolScanner.class)
    public AgentToolScanner weftAgentToolScanner(ToolRegistry tools) {
        return new AgentToolScanner(tools);
    }

    /* ---------------------------------------------------------------- workflows */

    @Bean
    @ConditionalOnMissingBean(WorkflowStore.class)
    public WorkflowStore weftWorkflowStore(JdbcClient jdbc, JsonCodec json) {
        return new WorkflowStore(jdbc, json);
    }

    @Bean
    @ConditionalOnMissingBean(WorkflowValidator.class)
    public WorkflowValidator weftWorkflowValidator(Expressions expressions, ToolRegistry tools) {
        return new WorkflowValidator(expressions, tools);
    }

    @Bean
    @ConditionalOnMissingBean(AgentProfileStore.class)
    public AgentProfileStore weftAgentProfileStore(JdbcClient jdbc, JsonCodec json) {
        return new AgentProfileStore(jdbc, json);
    }

    @Bean
    @ConditionalOnMissingBean(AgentProfileService.class)
    public AgentProfileService weftAgentProfileService(AgentProfileStore profiles, WorkflowValidator validator) {
        return new AgentProfileService(profiles, validator);
    }

    @Bean
    @ConditionalOnMissingBean(WorkflowService.class)
    public WorkflowService weftWorkflowService(WorkflowStore store, WorkflowValidator validator, JsonCodec json,
                                               AgentProfileStore profiles) {
        return new WorkflowService(store, validator, json, profiles);
    }

    @Bean
    @ConditionalOnMissingBean(WorkflowRegistrar.class)
    public WorkflowRegistrar weftWorkflowRegistrar(WorkflowService workflows,
                                                   ObjectProvider<Workflow> workflowBeans) {
        return new WorkflowRegistrar(workflows, workflowBeans);
    }

    /* --------------------------------------------------------------------- runs */

    @Bean
    @ConditionalOnMissingBean(RunStore.class)
    public RunStore weftRunStore(JdbcClient jdbc, JsonCodec json) {
        return new RunStore(jdbc, json);
    }

    @Bean
    @ConditionalOnMissingBean(StepStore.class)
    public StepStore weftStepStore(JdbcClient jdbc, JsonCodec json) {
        return new StepStore(jdbc, json);
    }

    @Bean
    @ConditionalOnMissingBean(AttemptStore.class)
    public AttemptStore weftAttemptStore(JdbcClient jdbc) {
        return new AttemptStore(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean(ApprovalDecisionStore.class)
    public ApprovalDecisionStore weftApprovalDecisionStore(JdbcClient jdbc) {
        return new ApprovalDecisionStore(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean(EventStore.class)
    public EventStore weftEventStore(JdbcClient jdbc, JsonCodec json) {
        return new EventStore(jdbc, json);
    }

    /* ------------------------------------------------------------------- agent */

    @Bean
    @ConditionalOnMissingBean(AgentStateStore.class)
    public AgentStateStore weftAgentStateStore(JdbcClient jdbc, JsonCodec json) {
        return new AgentStateStore(jdbc, json);
    }

    @Bean
    @ConditionalOnMissingBean(AgentToolCallStore.class)
    public AgentToolCallStore weftAgentToolCallStore(JdbcClient jdbc, JsonCodec json) {
        return new AgentToolCallStore(jdbc, json);
    }

    @Bean
    @ConditionalOnMissingBean(AgentToolDecisionStore.class)
    public AgentToolDecisionStore weftAgentToolDecisionStore(JdbcClient jdbc) {
        return new AgentToolDecisionStore(jdbc);
    }

    // Agent model selection mirrors weft.llm.provider: "mock" (or absent) uses the
    // deterministic offline tool-calling model, "openai" calls an OpenAI-compatible
    // /chat/completions endpoint, and any user-defined ToolCallingModel bean replaces both.
    @Bean
    @ConditionalOnMissingBean(ToolCallingModel.class)
    @ConditionalOnProperty(prefix = "weft.llm", name = "provider", havingValue = "mock", matchIfMissing = true)
    public MockAgentModel weftMockAgentModel(JsonCodec json, LlmPricing pricing) {
        return new MockAgentModel(json, pricing);
    }

    @Bean
    @ConditionalOnMissingBean(ToolCallingModel.class)
    @ConditionalOnProperty(prefix = "weft.llm", name = "provider", havingValue = "openai")
    public OpenAiCompatibleToolCallingModel weftOpenAiToolCallingModel(HttpClient http, WeftProperties properties,
                                                                       JsonCodec json, LlmPricing pricing) {
        return new OpenAiCompatibleToolCallingModel(http, properties, json, pricing);
    }

    @Bean
    @ConditionalOnMissingBean(AgentPersistenceService.class)
    public AgentPersistenceService weftAgentPersistenceService(TransactionTemplate tx, StepStore steps, RunStore runs,
                                                               AttemptStore attempts, EventStore events,
                                                               AgentStateStore states, AgentToolCallStore toolCalls,
                                                               WeftMetrics metrics) {
        return new AgentPersistenceService(tx, steps, runs, attempts, events, states, toolCalls, metrics);
    }

    @Bean
    @ConditionalOnMissingBean(RunViewFactory.class)
    public RunViewFactory weftRunViewFactory(Clock clock, AgentStateStore agentStates,
                                             AgentToolCallStore agentToolCalls,
                                             AgentToolDecisionStore agentToolDecisions) {
        return new RunViewFactory(clock, agentStates, agentToolCalls, agentToolDecisions);
    }

    /* ------------------------------------------------------------------- engine */

    /**
     * Uses the application's MeterRegistry when one exists (Boot actuator/metrics
     * auto-configuration) and falls back to a private SimpleMeterRegistry otherwise, so the
     * engine starts in a plain Spring Boot app that has no actuator or exporter on the classpath.
     */
    @Bean
    @ConditionalOnMissingBean(WeftMetrics.class)
    public WeftMetrics weftMetrics(ObjectProvider<MeterRegistry> registry, StepStore steps) {
        return new WeftMetrics(registry.getIfAvailable(SimpleMeterRegistry::new), steps);
    }

    @Bean
    @ConditionalOnMissingBean(Advancer.class)
    public Advancer weftAdvancer(RunStore runs, StepStore steps, EventStore events, Expressions expressions,
                                 WeftMetrics metrics) {
        return new Advancer(runs, steps, events, expressions, metrics);
    }

    @Bean
    @ConditionalOnMissingBean(StepLifecycleService.class)
    public StepLifecycleService weftStepLifecycleService(RunStore runs, StepStore steps, AttemptStore attempts,
                                                         EventStore events, Advancer advancer, WeftMetrics metrics,
                                                         TransactionTemplate tx, WeftProperties properties,
                                                         Clock clock, AgentToolCallStore agentToolCalls,
                                                         AgentStateStore agentStates) {
        return new StepLifecycleService(runs, steps, attempts, events, advancer, metrics, tx, properties, clock,
                agentToolCalls, agentStates);
    }

    @Bean
    @ConditionalOnMissingBean(AgentLoopExecutor.class)
    public AgentLoopExecutor weftAgentLoopExecutor(WeftProperties properties, Expressions expressions, JsonCodec json,
                                                   ToolRegistry tools, ToolExecutor toolExecutor,
                                                   ToolCallingModel model, AgentPersistenceService persistence,
                                                   StepLifecycleService lifecycle) {
        return new AgentLoopExecutor(properties, expressions, json, tools, toolExecutor, model, persistence, lifecycle);
    }

    @Bean
    @ConditionalOnMissingBean(RunService.class)
    public RunService weftRunService(RunStore runs, StepStore steps, AttemptStore attempts, EventStore events,
                                     WorkflowStore workflows, RunViewFactory views, ApprovalDecisionStore decisions,
                                     Advancer advancer, WeftMetrics metrics, JsonCodec json, TransactionTemplate tx,
                                     AgentStateStore agentStates, AgentToolCallStore agentToolCalls) {
        return new RunService(runs, steps, attempts, events, workflows, views, decisions, advancer, metrics, json, tx,
                agentStates, agentToolCalls);
    }

    @Bean
    @ConditionalOnMissingBean(ApprovalService.class)
    public ApprovalService weftApprovalService(StepStore steps, RunStore runs, AttemptStore attempts, EventStore events,
                                               ApprovalDecisionStore decisions, RunViewFactory views, Advancer advancer,
                                               WeftMetrics metrics, TransactionTemplate tx, Clock clock,
                                               AgentToolCallStore agentToolCalls,
                                               AgentToolDecisionStore agentToolDecisions,
                                               AgentStateStore agentStates) {
        return new ApprovalService(steps, runs, attempts, events, decisions, views, advancer, metrics, tx, clock,
                agentToolCalls, agentToolDecisions, agentStates);
    }

    /* ------------------------------------------------------------------ executors */

    @Bean
    @ConditionalOnMissingBean(LlmPricing.class)
    public LlmPricing weftLlmPricing(WeftProperties properties) {
        return new LlmPricing(properties);
    }

    // Provider selection: "mock" (or absent) uses the deterministic offline provider,
    // "openai" calls an OpenAI-compatible /chat/completions endpoint, and a user-defined
    // LlmProvider bean replaces both. @ConditionalOnMissingBean lets the app's bean win.
    @Bean
    @ConditionalOnMissingBean(LlmProvider.class)
    @ConditionalOnProperty(prefix = "weft.llm", name = "provider", havingValue = "mock", matchIfMissing = true)
    public MockLlmProvider weftMockLlmProvider(JsonCodec json, LlmPricing pricing) {
        return new MockLlmProvider(json, pricing);
    }

    @Bean
    @ConditionalOnMissingBean(LlmProvider.class)
    @ConditionalOnProperty(prefix = "weft.llm", name = "provider", havingValue = "openai")
    public OpenAiCompatibleLlmProvider weftOpenAiLlmProvider(HttpClient http, WeftProperties properties, JsonCodec json,
                                                             LlmPricing pricing) {
        return new OpenAiCompatibleLlmProvider(http, properties, json, pricing);
    }

    @Bean
    @ConditionalOnMissingBean(LlmExecutor.class)
    public LlmExecutor weftLlmExecutor(LlmProvider provider, Expressions expressions, JsonCodec json,
                                       WeftProperties properties) {
        return new LlmExecutor(provider, expressions, json, properties);
    }

    @Bean
    @ConditionalOnMissingBean(HttpExecutor.class)
    public HttpExecutor weftHttpExecutor(HttpClient client, Expressions expressions, JsonCodec json) {
        return new HttpExecutor(client, expressions, json);
    }

    @Bean
    @ConditionalOnMissingBean(WorkerLoop.class)
    public WorkerLoop weftWorkerLoop(WeftProperties properties, StepLifecycleService lifecycle, RunStore runs,
                                     StepStore steps, LlmExecutor llmExecutor, HttpExecutor httpExecutor,
                                     ToolExecutor toolExecutor, AgentLoopExecutor agentExecutor,
                                     Expressions expressions, JsonCodec json,
                                     @Qualifier("stepExecutor") ExecutorService stepExecutor) {
        return new WorkerLoop(properties, lifecycle, runs, steps, llmExecutor, httpExecutor, toolExecutor,
                agentExecutor, expressions, json, stepExecutor);
    }
}
