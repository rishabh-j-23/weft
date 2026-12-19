package dev.weft.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class WeftJwtAuthenticationConverterTest {

    private final WeftJwtAuthenticationConverter converter = new WeftJwtAuthenticationConverter();

    private Jwt.Builder base() {
        return Jwt.withTokenValue("token")
                .header("alg", "none")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60));
    }

    @Test
    void mapsRoleClaimsAndScopesToRoleAuthorities() {
        Jwt jwt = base()
                .subject("alice")
                .claim("roles", List.of("REVIEWER", "Role_Finance"))
                .claim("groups", "ops")
                .claim("scope", "weft.runner weft.admin")
                .build();

        JwtAuthenticationToken token = (JwtAuthenticationToken) converter.convert(jwt);

        assertThat(token.getName()).isEqualTo("alice");
        assertThat(token.getAuthorities()).extracting("authority").containsExactlyInAnyOrder(
                "ROLE_REVIEWER", "ROLE_FINANCE", "ROLE_OPS", "ROLE_WEFT.RUNNER", "ROLE_WEFT.ADMIN");
    }

    @Test
    void acceptsSpaceSeparatedRolesAndScpArrayClaims() {
        Jwt jwt = base()
                .subject("bob")
                .claim("roles", "reviewer finance")
                .claim("scp", List.of("read", "write"))
                .build();

        JwtAuthenticationToken token = (JwtAuthenticationToken) converter.convert(jwt);

        assertThat(token.getName()).isEqualTo("bob");
        assertThat(token.getAuthorities()).extracting("authority").containsExactlyInAnyOrder(
                "ROLE_REVIEWER", "ROLE_FINANCE", "ROLE_READ", "ROLE_WRITE");
    }

    @Test
    void handlesTokensWithoutRolesAndFallsBackToPreferredUsername() {
        Jwt jwt = base().claim("preferred_username", "carol").build();

        JwtAuthenticationToken token = (JwtAuthenticationToken) converter.convert(jwt);

        assertThat(token.getName()).isEqualTo("carol");
        assertThat(token.getAuthorities()).isEmpty();
    }
}
