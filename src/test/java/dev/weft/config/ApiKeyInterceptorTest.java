package dev.weft.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ApiKeyInterceptorTest {

    private final ApiKeyInterceptor interceptor = new ApiKeyInterceptor("s3cret-key");

    private MockHttpServletRequest request(String method) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/runs");
        return request;
    }

    @Test
    void readsAreAlwaysAllowed() throws Exception {
        assertThat(interceptor.preHandle(request("GET"), new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(interceptor.preHandle(request("HEAD"), new MockHttpServletResponse(), new Object())).isTrue();
    }

    @Test
    void writesWithoutKeyAreRejectedWithJsonError() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = interceptor.preHandle(request("POST"), response, new Object());

        assertThat(allowed).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("UNAUTHORIZED");
    }

    @Test
    void writesWithHeaderKeyAreAllowed() throws Exception {
        MockHttpServletRequest request = request("POST");
        request.addHeader("X-API-Key", "s3cret-key");
        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), new Object())).isTrue();
    }

    @Test
    void writesWithBearerTokenAreAllowed() throws Exception {
        MockHttpServletRequest request = request("POST");
        request.addHeader("Authorization", "Bearer s3cret-key");
        assertThat(interceptor.preHandle(request, new MockHttpServletResponse(), new Object())).isTrue();
    }

    @Test
    void wrongKeyIsRejected() throws Exception {
        MockHttpServletRequest request = request("POST");
        request.addHeader("X-API-Key", "s3cret-key ");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }
}
