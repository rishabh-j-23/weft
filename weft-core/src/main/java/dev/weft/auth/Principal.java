package dev.weft.auth;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Authenticated caller identity passed into workflow operations: a stable subject
 * (username, email, service account, ...) and application role names such as
 * {@code REQUESTER}, {@code REVIEWER}, {@code FINANCE}, or {@code ADMIN}.
 *
 * <p>Roles are normalised to trimmed upper-case names with any {@code ROLE_} prefix
 * removed, so Spring Security authorities, JWT claims, and workflow approval policies
 * compare the same tokens. Weft never stores users or passwords; authentication is
 * the host application's job (for example via Spring Security or an OIDC provider).
 */
public record Principal(String subject, Set<String> roles) {

    public Principal {
        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("principal subject must not be blank");
        }
        subject = subject.trim();
        if (subject.length() > 200) {
            throw new IllegalArgumentException("principal subject must be at most 200 characters");
        }
        Set<String> normalised = new LinkedHashSet<>();
        if (roles != null) {
            for (String role : roles) {
                String cleaned = normaliseRole(role);
                if (!cleaned.isEmpty()) {
                    normalised.add(cleaned);
                }
            }
        }
        roles = Collections.unmodifiableSet(normalised);
    }

    public static Principal of(String subject, String... roles) {
        Set<String> set = new LinkedHashSet<>();
        if (roles != null) {
            for (String role : roles) {
                if (role != null) {
                    set.add(role);
                }
            }
        }
        return new Principal(subject, set);
    }

    public boolean hasRole(String role) {
        return !normaliseRole(role).isEmpty() && roles.contains(normaliseRole(role));
    }

    public boolean hasAnyRole(Collection<String> candidates) {
        if (candidates == null) {
            return false;
        }
        for (String candidate : candidates) {
            if (hasRole(candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Trims, strips a leading {@code ROLE_} (case-insensitive), and upper-cases a role
     * name. Null becomes an empty string.
     */
    public static String normaliseRole(String role) {
        if (role == null) {
            return "";
        }
        String cleaned = role.trim();
        if (cleaned.regionMatches(true, 0, "ROLE_", 0, 5)) {
            cleaned = cleaned.substring(5).trim();
        }
        return cleaned.toUpperCase(Locale.ROOT);
    }
}
