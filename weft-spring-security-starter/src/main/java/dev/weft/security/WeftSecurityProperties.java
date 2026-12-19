package dev.weft.security;

import dev.weft.auth.Principal;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings for the optional Spring Security starter. {@code mode=basic} uses HTTP Basic
 * (the demo's in-memory users or any {@code UserDetailsService} / {@code AuthenticationManager}
 * bean); {@code mode=jwt} configures an OAuth2 resource server whose {@code JwtDecoder}
 * comes from Spring Boot's {@code spring.security.oauth2.resourceserver.jwt.*} properties.
 */
@ConfigurationProperties(prefix = "weft.security")
public record WeftSecurityProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("basic") String mode,
        @DefaultValue("RUNNER") String runnerRole,
        @DefaultValue("ADMIN") String adminRole) {

    public WeftSecurityProperties {
        mode = mode == null || mode.isBlank() ? "basic" : mode.trim().toLowerCase(Locale.ROOT);
        runnerRole = roleOrDefault(runnerRole, "RUNNER");
        adminRole = roleOrDefault(adminRole, "ADMIN");
    }

    public boolean basicMode() {
        return "basic".equals(mode);
    }

    public boolean jwtMode() {
        return "jwt".equals(mode);
    }

    private static String roleOrDefault(String value, String fallback) {
        String normalised = Principal.normaliseRole(value);
        return normalised.isEmpty() ? fallback : normalised;
    }
}
