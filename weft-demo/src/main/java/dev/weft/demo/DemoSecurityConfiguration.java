package dev.weft.demo;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

/**
 * Demo-only in-memory accounts for HTTP Basic authentication. Passwords intentionally equal
 * usernames so the local dashboard and scripts work without setup; a real application
 * replaces this with its own OIDC/JWT resource server ({@code weft.security.mode=jwt}) or
 * identity-aware user service.
 *
 * <p>BCrypt is configured with the minimum cost (4) because stateless HTTP Basic verifies
 * the password on <em>every</em> request; with the default cost (10) that check dominated
 * API latency in local measurements. Cost 4 is acceptable only for these public demo
 * accounts — never for real credentials.
 *
 * <p>Roles: {@code requester} can submit runs; {@code reviewer} can submit and review
 * (level 1); {@code finance} can review (level 2); {@code admin} can register workflows and
 * read actuator metrics. The demo's refund-triage approval needs two distinct approvals
 * from REVIEWER/FINANCE and forbids the requester from approving their own run.
 */
@Configuration(proxyBeanMethods = false)
public class DemoSecurityConfiguration {

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(4);
    }

    @Bean
    UserDetailsService weftDemoUsers(PasswordEncoder encoder) {
        return new InMemoryUserDetailsManager(
                user("requester", encoder, "RUNNER"),
                user("reviewer", encoder, "RUNNER", "REVIEWER"),
                user("finance", encoder, "FINANCE"),
                user("admin", encoder, "ADMIN"));
    }

    private static UserDetails user(String username, PasswordEncoder encoder, String... roles) {
        return User.withUsername(username)
                .password(encoder.encode(username))
                .roles(roles)
                .build();
    }
}
