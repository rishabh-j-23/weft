package dev.weft.autoconfigure;

import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.run.ApprovalService;
import dev.weft.run.RunService;
import dev.weft.config.WeftProperties;
import dev.weft.web.AgentProfileController;
import dev.weft.web.ApiExceptionHandler;
import dev.weft.web.ConfigController;
import dev.weft.web.PrincipalResolver;
import dev.weft.web.RequestIdFilter;
import dev.weft.web.RunController;
import dev.weft.web.StatsController;
import dev.weft.web.StatsExtension;
import dev.weft.web.ToolController;
import dev.weft.web.WeftWebConfig;
import dev.weft.web.WorkflowController;
import dev.weft.workflow.AgentProfileService;
import dev.weft.workflow.WorkflowService;
import dev.weft.tool.ToolRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.servlet.DispatcherServlet;

/**
 * Optional HTTP layer: the JSON API for runs, workflows, decisions, and stats, plus
 * request-id correlation, the error envelope, and optional API-key protection.
 *
 * <p>Disable it with {@code weft.http.enabled=false} to embed the engine in a worker
 * application that exposes no weft endpoints at all. The optional web layer also ships
 * the generic, customizable operations dashboard at {@code /weft/}
 * ({@code classpath:/META-INF/resources/weft/}); it talks only to the public JSON API so
 * it works in any host application using the starter.
 */
@AutoConfiguration(after = WeftAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({DispatcherServlet.class, JdbcClient.class})
@ConditionalOnBean(RunService.class)
@ConditionalOnProperty(prefix = "weft.http", name = "enabled", havingValue = "true", matchIfMissing = true)
public class WeftWebAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(PrincipalResolver.class)
    public PrincipalResolver weftPrincipalResolver() {
        // No authentication configured: controllers fall back to legacy request fields.
        return request -> null;
    }

    @Bean
    @ConditionalOnMissingBean(RunController.class)
    public RunController weftRunController(RunService runs, ApprovalService approvals, PrincipalResolver principals) {
        return new RunController(runs, approvals, principals);
    }

    @Bean
    @ConditionalOnMissingBean(WorkflowController.class)
    public WorkflowController weftWorkflowController(WorkflowService workflows, JsonCodec json) {
        return new WorkflowController(workflows, json);
    }

    @Bean
    @ConditionalOnMissingBean(ToolController.class)
    public ToolController weftToolController(ToolRegistry tools) {
        return new ToolController(tools);
    }

    @Bean
    @ConditionalOnMissingBean(ConfigController.class)
    public ConfigController weftConfigController(WeftProperties properties, Environment environment) {
        return new ConfigController(properties, environment);
    }

    @Bean
    @ConditionalOnMissingBean(AgentProfileController.class)
    public AgentProfileController weftAgentProfileController(AgentProfileService profiles) {
        return new AgentProfileController(profiles);
    }

    @Bean
    @ConditionalOnMissingBean(StatsController.class)
    public StatsController weftStatsController(JdbcClient jdbc, ObjectProvider<StatsExtension> extensions) {
        return new StatsController(jdbc, extensions.orderedStream().toList());
    }

    @Bean
    @ConditionalOnMissingBean(ApiExceptionHandler.class)
    public ApiExceptionHandler weftApiExceptionHandler() {
        return new ApiExceptionHandler();
    }

    @Bean
    @ConditionalOnMissingBean(RequestIdFilter.class)
    public RequestIdFilter weftRequestIdFilter() {
        return new RequestIdFilter();
    }

    @Bean
    @ConditionalOnMissingBean(WeftWebConfig.class)
    public WeftWebConfig weftWebConfig(WeftProperties properties) {
        return new WeftWebConfig(properties);
    }
}
