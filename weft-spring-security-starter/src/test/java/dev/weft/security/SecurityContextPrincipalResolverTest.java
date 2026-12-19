package dev.weft.security;

import static org.assertj.core.api.Assertions.assertThat;

import dev.weft.auth.Principal;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class SecurityContextPrincipalResolverTest {

    private final SecurityContextPrincipalResolver resolver = new SecurityContextPrincipalResolver();

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void mapsAuthenticatedNameAndAuthoritiesToPrincipal() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "alice", "n/a", List.of(new SimpleGrantedAuthority("ROLE_REVIEWER"),
                new SimpleGrantedAuthority("ROLE_finance"))));

        Principal principal = resolver.resolve(null);

        assertThat(principal).isNotNull();
        assertThat(principal.subject()).isEqualTo("alice");
        assertThat(principal.roles()).containsExactlyInAnyOrder("REVIEWER", "FINANCE");
        assertThat(principal.hasRole("reviewer")).isTrue();
    }

    @Test
    void returnsNullForAnonymousOrMissingAuthentication() {
        assertThat(resolver.resolve(null)).isNull();

        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        assertThat(resolver.resolve(null)).isNull();
    }
}
