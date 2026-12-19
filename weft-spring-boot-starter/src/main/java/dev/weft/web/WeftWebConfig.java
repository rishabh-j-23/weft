package dev.weft.web;

import dev.weft.config.WeftProperties;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Wires the optional API-key interceptor onto {@code /api/**} when a key is configured,
 * and redirects {@code /weft} and {@code /weft/} to the bundled operations dashboard
 * ({@code classpath:/META-INF/resources/weft/index.html}).
 */
public class WeftWebConfig implements WebMvcConfigurer {

    private final WeftProperties properties;

    public WeftWebConfig(WeftProperties properties) {
        this.properties = properties;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (properties.apiKeyConfigured()) {
            registry.addInterceptor(new ApiKeyInterceptor(properties.apiKey()))
                    .addPathPatterns("/api/**");
        }
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/weft", "/weft/index.html");
        registry.addRedirectViewController("/weft/", "/weft/index.html");
    }
}
