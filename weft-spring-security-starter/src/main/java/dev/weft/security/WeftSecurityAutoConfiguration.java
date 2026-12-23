package dev.weft.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.weft.autoconfigure.WeftAutoConfiguration;
import dev.weft.autoconfigure.WeftWebAutoConfiguration;
import dev.weft.run.RunService;
import dev.weft.web.PrincipalResolver;
import dev.weft.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

/**
 * Optional Spring Security auto-configuration for weft's HTTP API.
 *
 * <p>Runs before {@link WeftWebAutoConfiguration} (and before Boot's default web
 * security) so its {@link PrincipalResolver} bean is the one the controllers receive and
 * its {@link SecurityFilterChain} is the one Boot uses. Everything backs off when the app
 * defines its own {@code SecurityFilterChain} or {@code PrincipalResolver}.
 *
 * <p>Endpoint policy (all stateless, CSRF disabled, JSON 401/403 envelopes):
 * <ul>
 *   <li>public: dashboard static files ({@code /}, {@code /app.js}, ...), the bundled
 *       operations dashboard ({@code /weft}, {@code /weft/**}), health/info actuator
 *       endpoints, {@code /api/demo/**} (demo stand-in systems called by tools), and
 *       {@code /error};</li>
 *   <li>{@code POST /api/workflows} and {@code POST}/{@code PUT}/{@code DELETE}
 *       {@code /api/agent-profiles/**}: {@code adminRole} (default ADMIN);</li>
 *   <li>{@code GET /api/config}: {@code adminRole} (read-only effective configuration,
 *       secrets masked); {@code GET /api/tools} and {@code GET /api/agent-profiles} are
 *       available to any authenticated API user;</li>
 *   <li>{@code POST /api/runs}: {@code runnerRole} (default RUNNER) or ADMIN;</li>
 *   <li>{@code POST /api/runs/*&#47;retry}: {@code adminRole} (default ADMIN), like workflow
 *       registration — manual retry is an operator action;</li>
 *   <li>other {@code /api/**}: authenticated (workflow-specific approval roles are
 *       enforced inside {@code ApprovalService});</li>
 *   <li>other {@code /actuator/**} (including {@code /actuator/prometheus}): ADMIN.</li>
 * </ul>
 */
@AutoConfiguration(after = WeftAutoConfiguration.class, before = {WeftWebAutoConfiguration.class, SecurityAutoConfiguration.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({SecurityFilterChain.class, HttpSecurity.class})
@ConditionalOnBean(RunService.class)
@ConditionalOnProperty(prefix = "weft.security", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(WeftSecurityProperties.class)
public class WeftSecurityAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(PrincipalResolver.class)
    public PrincipalResolver weftSecurityPrincipalResolver() {
        return new SecurityContextPrincipalResolver();
    }

    @Bean
    @ConditionalOnMissingBean(SecurityFilterChain.class)
    public SecurityFilterChain weftSecurityFilterChain(HttpSecurity http, WeftSecurityProperties properties,
                                                       ObjectMapper objectMapper) throws Exception {
        if (!properties.basicMode() && !properties.jwtMode()) {
            throw new IllegalStateException("Unsupported weft.security.mode '" + properties.mode()
                    + "' (expected 'basic' or 'jwt')");
        }
        ResponseWriter writer = new ResponseWriter(objectMapper);
        AuthenticationEntryPoint entryPoint = new JsonAuthenticationEntryPoint(writer, properties.basicMode());
        AccessDeniedHandler deniedHandler = new JsonAccessDeniedHandler(writer);

        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex.authenticationEntryPoint(entryPoint).accessDeniedHandler(deniedHandler))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/", "/index.html", "/app.js", "/styles.css", "/favicon.ico", "/error").permitAll()
                        // Bundled generic operations dashboard (static assets only; its API calls are authenticated).
                        .requestMatchers("/weft", "/weft/**").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        // Demo stand-in CRM/refunds endpoints are called by Java tools without user context.
                        .requestMatchers("/api/demo/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/workflows").hasRole(properties.adminRole())
                        .requestMatchers(HttpMethod.POST, "/api/agent-profiles", "/api/agent-profiles/**")
                        .hasRole(properties.adminRole())
                        .requestMatchers(HttpMethod.PUT, "/api/agent-profiles/**").hasRole(properties.adminRole())
                        .requestMatchers(HttpMethod.DELETE, "/api/agent-profiles/**").hasRole(properties.adminRole())
                        .requestMatchers("/api/config").hasRole(properties.adminRole())
                        .requestMatchers(HttpMethod.POST, "/api/runs/*/retry").hasRole(properties.adminRole())
                        .requestMatchers(HttpMethod.POST, "/api/runs")
                        .hasAnyRole(properties.runnerRole(), properties.adminRole())
                        .requestMatchers("/api/**").authenticated()
                        .requestMatchers("/actuator/**").hasRole(properties.adminRole())
                        .anyRequest().authenticated());

        if (properties.basicMode()) {
            http.httpBasic(basic -> basic.authenticationEntryPoint(entryPoint));
        } else {
            http.oauth2ResourceServer(oauth -> oauth
                    .authenticationEntryPoint(entryPoint)
                    .accessDeniedHandler(deniedHandler)
                    .jwt(jwt -> jwt.jwtAuthenticationConverter(new WeftJwtAuthenticationConverter())));
        }
        return http.build();
    }

    /**
     * Writes the same JSON envelope the rest of the API uses, including the request id
     * that RequestIdFilter placed in MDC.
     */
    private static final class ResponseWriter {

        private final ObjectMapper objectMapper;

        private ResponseWriter(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
        }

        void write(HttpServletResponse response, int status, String code, String message) throws IOException {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", Map.of("code", code, "message", message));
            body.put("requestId", MDC.get(RequestIdFilter.MDC_KEY));
            body.put("timestamp", Instant.now().toString());
            response.setStatus(status);
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(objectMapper.writeValueAsString(body));
        }
    }

    private static final class JsonAuthenticationEntryPoint implements AuthenticationEntryPoint {

        private final ResponseWriter writer;
        private final boolean basicChallenge;

        private JsonAuthenticationEntryPoint(ResponseWriter writer, boolean basicChallenge) {
            this.writer = writer;
            this.basicChallenge = basicChallenge;
        }

        @Override
        public void commence(HttpServletRequest request, HttpServletResponse response,
                             AuthenticationException authException) throws IOException {
            // Browser fetch/XHR calls identify themselves so a failed login returns a normal
            // JSON 401 instead of popping the browser's native Basic-auth dialog (which would
            // hang programmatic clients waiting for the challenge prompt).
            if (basicChallenge && !isAjax(request)) {
                response.setHeader("WWW-Authenticate", "Basic realm=\"weft\"");
            }
            writer.write(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                    "Authentication is required for this request");
        }

        private static boolean isAjax(HttpServletRequest request) {
            String requestedWith = request.getHeader("X-Requested-With");
            return requestedWith != null && "XMLHttpRequest".equalsIgnoreCase(requestedWith.trim());
        }
    }

    private static final class JsonAccessDeniedHandler implements AccessDeniedHandler {

        private final ResponseWriter writer;

        private JsonAccessDeniedHandler(ResponseWriter writer) {
            this.writer = writer;
        }

        @Override
        public void handle(HttpServletRequest request, HttpServletResponse response,
                           AccessDeniedException accessDeniedException) throws IOException {
            writer.write(response, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN",
                    "The authenticated principal is not allowed to perform this request");
        }
    }
}
