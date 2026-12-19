package dev.weft.security;

import dev.weft.auth.Principal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Maps JWT claims to Spring Security authorities and a {@link JwtAuthenticationToken}
 * whose name is the token subject. Role-like claims ({@code roles}, {@code groups},
 * {@code role}) and OAuth scopes ({@code scope}, {@code scp}) become {@code ROLE_*}
 * authorities (values may be a space-separated string or a JSON array), which
 * {@link SecurityContextPrincipalResolver} converts back into normalised role names for
 * {@code ApprovalConfig.approverRoles} policies.
 *
 * <p>Expected token shape example: {@code {"sub":"alice","roles":["REVIEWER","FINANCE"]}}
 * or {@code {"sub":"alice","scope":"weft.runner weft.reviewer"}}.
 */
public class WeftJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    private static final List<String> ROLE_CLAIMS = List.of("roles", "groups", "role");

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        Set<String> authorities = new LinkedHashSet<>();
        for (String claim : ROLE_CLAIMS) {
            addValues(jwt.getClaims().get(claim), authorities);
        }
        for (String claim : List.of("scope", "scp")) {
            addValues(jwt.getClaims().get(claim), authorities);
        }
        List<GrantedAuthority> granted = new ArrayList<>();
        for (String value : authorities) {
            granted.add(new SimpleGrantedAuthority("ROLE_" + Principal.normaliseRole(value)));
        }
        String name = jwt.getSubject();
        if (name == null || name.isBlank()) {
            name = jwt.getClaimAsString("preferred_username");
        }
        return new JwtAuthenticationToken(jwt, granted, name);
    }

    private static void addValues(Object claim, Set<String> out) {
        if (claim == null) {
            return;
        }
        if (claim instanceof Collection<?> values) {
            for (Object value : values) {
                addValues(value, out);
            }
            return;
        }
        if (claim instanceof String text) {
            for (String part : text.trim().split("\\s+")) {
                String role = Principal.normaliseRole(part);
                if (!role.isEmpty()) {
                    out.add(role);
                }
            }
            return;
        }
        if (claim instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                addValues(value, out);
            }
            return;
        }
        String role = Principal.normaliseRole(String.valueOf(claim));
        if (!role.isEmpty()) {
            out.add(role);
        }
    }
}
