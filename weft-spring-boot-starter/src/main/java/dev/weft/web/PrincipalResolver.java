package dev.weft.web;

import dev.weft.auth.Principal;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Resolves the authenticated caller for a weft HTTP request.
 *
 * <p>The starter's default resolver returns {@code null}, meaning "this application has
 * not configured authentication": controllers then fall back to the legacy request fields
 * ({@code decidedBy} on a decision, and no creator on a run). A security integration (for
 * example {@code weft-spring-security-starter}) provides a bean that reads the
 * authenticated principal from the security context, and then role policies and
 * separation-of-duties are enforced.
 */
@FunctionalInterface
public interface PrincipalResolver {

    /**
     * @return the authenticated principal, or {@code null} when no authentication is configured
     */
    Principal resolve(HttpServletRequest request);
}
