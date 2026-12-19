package dev.weft.security;

import dev.weft.auth.Principal;
import dev.weft.web.PrincipalResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Resolves the current request's {@link Principal} from the Spring Security context.
 * Returns {@code null} for anonymous or unauthenticated requests, letting the starter's
 * secured endpoints reject them with 401 before a controller runs.
 */
public class SecurityContextPrincipalResolver implements PrincipalResolver {

    @Override
    public Principal resolve(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        String subject = authentication.getName();
        if (subject == null || subject.isBlank()) {
            return null;
        }
        Set<String> roles = new LinkedHashSet<>();
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String role = Principal.normaliseRole(authority.getAuthority());
            if (!role.isEmpty()) {
                roles.add(role);
            }
        }
        return new Principal(subject, roles);
    }
}
