package dev.weft.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Optional write protection. When {@code weft.api-key} (env {@code WEFT_API_KEY}) is
 * set, every state-changing {@code /api} request must present it as {@code X-API-Key}
 * or a Bearer token. Reads and static assets stay open so the dashboard is easy to
 * inspect without configuring a key; note this is a single shared key, not RBAC.
 */
public class ApiKeyInterceptor implements HandlerInterceptor {

    private final byte[] expected;

    public ApiKeyInterceptor(String apiKey) {
        this.expected = apiKey.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String method = request.getMethod();
        if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)) {
            return true;
        }
        String supplied = request.getHeader("X-API-Key");
        if (supplied == null) {
            String auth = request.getHeader("Authorization");
            if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                supplied = auth.substring(7);
            }
        }
        if (supplied != null && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
            return true;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"A valid API key is required for this request.\"}}");
        return false;
    }
}
