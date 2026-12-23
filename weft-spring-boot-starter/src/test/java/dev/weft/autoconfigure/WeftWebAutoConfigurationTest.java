package dev.weft.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.common.JsonCodec;
import dev.weft.config.WeftProperties;
import dev.weft.run.ApprovalService;
import dev.weft.run.RunService;
import dev.weft.tool.ToolRegistry;
import dev.weft.web.AgentProfileController;
import dev.weft.web.ApiExceptionHandler;
import dev.weft.web.ConfigController;
import dev.weft.web.RequestIdFilter;
import dev.weft.web.RunController;
import dev.weft.web.StatsController;
import dev.weft.web.ToolController;
import dev.weft.web.WeftWebConfig;
import dev.weft.web.WorkflowController;
import dev.weft.workflow.AgentProfileService;
import dev.weft.workflow.WorkflowService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;

class WeftWebAutoConfigurationTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WeftWebAutoConfiguration.class))
            .withBean(RunService.class, () -> mock(RunService.class))
            .withBean(ApprovalService.class, () -> mock(ApprovalService.class))
            .withBean(WorkflowService.class, () -> mock(WorkflowService.class))
            .withBean(ToolRegistry.class, () -> mock(ToolRegistry.class))
            .withBean(AgentProfileService.class, () -> mock(AgentProfileService.class))
            .withBean(JsonCodec.class, () -> new JsonCodec(new ObjectMapper()))
            .withBean(JdbcClient.class, () -> mock(JdbcClient.class))
            .withBean(WeftProperties.class, () -> new WeftProperties(null, null, null, null));

    @Test
    void registersTheHttpLayerByDefaultWhenCoreBeansArePresent() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(RunController.class);
            assertThat(context).hasSingleBean(WorkflowController.class);
            assertThat(context).hasSingleBean(ToolController.class);
            assertThat(context).hasSingleBean(ConfigController.class);
            assertThat(context).hasSingleBean(AgentProfileController.class);
            assertThat(context).hasSingleBean(StatsController.class);
            assertThat(context).hasSingleBean(ApiExceptionHandler.class);
            assertThat(context).hasSingleBean(RequestIdFilter.class);
            assertThat(context).hasSingleBean(WeftWebConfig.class);
        });
    }

    @Test
    void httpLayerCanBeDisabledEntirely() {
        runner.withPropertyValues("weft.http.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(RunController.class);
            assertThat(context).doesNotHaveBean(WorkflowController.class);
            assertThat(context).doesNotHaveBean(ToolController.class);
            assertThat(context).doesNotHaveBean(ConfigController.class);
            assertThat(context).doesNotHaveBean(AgentProfileController.class);
            assertThat(context).doesNotHaveBean(StatsController.class);
            assertThat(context).doesNotHaveBean(ApiExceptionHandler.class);
            assertThat(context).doesNotHaveBean(RequestIdFilter.class);
            assertThat(context).doesNotHaveBean(WeftWebConfig.class);
        });
    }

    @Test
    void backsOffWhenCoreServicesAreMissing() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(WeftWebAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(RunController.class);
                    assertThat(context).doesNotHaveBean(StatsController.class);
                });
    }

    @Test
    void userDefinedControllerReplacesTheAutoConfiguredOne() {
        runner.withBean("customRunController", RunController.class, () -> mock(RunController.class))
                .run(context -> {
                    assertThat(context).hasBean("customRunController");
                    assertThat(context).doesNotHaveBean("weftRunController");
                    assertThat(context).hasSingleBean(RunController.class);
                    assertThat(context).hasSingleBean(WorkflowController.class);
                });
    }

    @Test
    void isNotRegisteredOutsideAServletWebApplication() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(WeftWebAutoConfiguration.class))
                .withBean(RunService.class, () -> mock(RunService.class))
                .withBean(ApprovalService.class, () -> mock(ApprovalService.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(RunController.class);
                });
    }
}
