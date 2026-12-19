package dev.weft.web;

import dev.weft.config.WeftProperties;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Wires the optional API-key interceptor onto {@code /api/**} when a key is configured.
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
}
