package dev.weft.autoconfigure;

import dev.weft.aop.AgentToolAspect;
import dev.weft.tool.ToolRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;

/**
 * Spring AOP support for {@code @AgentTool} methods. When {@code weft.aop.enabled=false}
 * (or AspectJ is not on the classpath) tools still run through their registered
 * handlers; only the Micrometer timer/counter and timing logs are skipped.
 */
@AutoConfiguration(after = WeftAutoConfiguration.class)
@ConditionalOnClass({Aspect.class, EnableAspectJAutoProxy.class, MeterRegistry.class})
@ConditionalOnBean(ToolRegistry.class)
@ConditionalOnProperty(prefix = "weft.aop", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableAspectJAutoProxy(proxyTargetClass = true)
public class WeftAopAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(AgentToolAspect.class)
    public AgentToolAspect weftAgentToolAspect(ObjectProvider<MeterRegistry> registry) {
        // Same fallback as WeftMetrics: instrument in-process even when the app has no
        // MeterRegistry bean; an actuator/Prometheus registry is used automatically when present.
        return new AgentToolAspect(registry.getIfAvailable(SimpleMeterRegistry::new));
    }
}
