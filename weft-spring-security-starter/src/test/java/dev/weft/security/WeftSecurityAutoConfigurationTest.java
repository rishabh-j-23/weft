package dev.weft.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import dev.weft.run.RunService;
import dev.weft.web.PrincipalResolver;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.security.web.SecurityFilterChain;

class WeftSecurityAutoConfigurationTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WeftSecurityAutoConfiguration.class))
            .withBean(RunService.class, () -> mock(RunService.class));

    @Test
    void registersPrincipalResolverAndBacksOffFromUserSecurityFilterChain() {
        SecurityFilterChain customChain = mock(SecurityFilterChain.class);
        runner.withBean(SecurityFilterChain.class, () -> customChain).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PrincipalResolver.class);
            assertThat(context.getBean(PrincipalResolver.class)).isInstanceOf(SecurityContextPrincipalResolver.class);
            assertThat(context).hasSingleBean(SecurityFilterChain.class);
            assertThat(context.getBean(SecurityFilterChain.class)).isSameAs(customChain);
        });
    }

    @Test
    void securityAutoConfigurationCanBeDisabled() {
        SecurityFilterChain userChain = mock(SecurityFilterChain.class);
        runner.withPropertyValues("weft.security.enabled=false")
                .withBean(SecurityFilterChain.class, () -> userChain)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(PrincipalResolver.class);
                    assertThat(context).hasSingleBean(SecurityFilterChain.class);
                });
    }

    @Test
    void userPrincipalResolverWinsOverTheSecurityResolver() {
        PrincipalResolver custom = request -> null;
        SecurityFilterChain customChain = mock(SecurityFilterChain.class);
        runner.withBean(PrincipalResolver.class, () -> custom)
                .withBean(SecurityFilterChain.class, () -> customChain)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(PrincipalResolver.class);
                    assertThat(context.getBean(PrincipalResolver.class)).isSameAs(custom);
                });
    }

    @Test
    void backsOffWhenCoreServicesAreMissing() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(WeftSecurityAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(PrincipalResolver.class);
                });
    }

    @Test
    void propertiesNormaliseModeAndRoleNames() {
        WeftSecurityProperties defaults = new WeftSecurityProperties(true, null, null, null);
        assertThat(defaults.mode()).isEqualTo("basic");
        assertThat(defaults.basicMode()).isTrue();
        assertThat(defaults.runnerRole()).isEqualTo("RUNNER");
        assertThat(defaults.adminRole()).isEqualTo("ADMIN");

        WeftSecurityProperties custom = new WeftSecurityProperties(true, " JWT ", "Role_requester", "role_ops");
        assertThat(custom.jwtMode()).isTrue();
        assertThat(custom.runnerRole()).isEqualTo("REQUESTER");
        assertThat(custom.adminRole()).isEqualTo("OPS");
    }
}
