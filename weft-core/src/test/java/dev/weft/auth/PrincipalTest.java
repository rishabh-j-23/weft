package dev.weft.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PrincipalTest {

    @Test
    void normalisesRolesAndIgnoresRolePrefix() {
        Principal principal = Principal.of("  alice  ", " Role_Reviewer ", "finance", "", null, "FINANCE");

        assertThat(principal.subject()).isEqualTo("alice");
        assertThat(principal.roles()).containsExactlyInAnyOrder("REVIEWER", "FINANCE");
        assertThat(principal.hasRole("reviewer")).isTrue();
        assertThat(principal.hasRole("ROLE_FINANCE")).isTrue();
        assertThat(principal.hasAnyRole(List.of("ADMIN", "finance"))).isTrue();
        assertThat(principal.hasRole("admin")).isFalse();
        assertThat(principal.hasRole(null)).isFalse();
        assertThat(principal.hasAnyRole(null)).isFalse();
    }

    @Test
    void rolesAreUnmodifiableAndEmptyWhenAbsent() {
        Principal principal = new Principal("bob", Set.of("REVIEWER"));
        assertThatThrownBy(() -> principal.roles().add("ADMIN")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(new Principal("bob", null).roles()).isEmpty();
    }

    @Test
    void rejectsBlankOrOversizedSubjects() {
        assertThatThrownBy(() -> new Principal(" ", Set.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Principal(null, Set.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Principal("x".repeat(201), Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 200");
    }
}
