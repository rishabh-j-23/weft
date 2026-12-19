package dev.weft.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final WeftProperties properties;

    public WebConfig(WeftProperties properties) {
        this.properties = properties;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (properties.apiKey() != null && !properties.apiKey().isBlank()) {
            registry.addInterceptor(new ApiKeyInterceptor(properties.apiKey().trim()))
                    .addPathPatterns("/api/**");
        }
    }
}
