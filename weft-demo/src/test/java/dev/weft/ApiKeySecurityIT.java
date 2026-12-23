package dev.weft;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.weft.demo.WeftDemoApplication;
import dev.weft.support.TestEnvironment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * When WEFT_API_KEY is configured, every state-changing API call must present it.
 * Reads and the demo stay open so a reviewer can inspect runs without the key.
 */
@SpringBootTest(classes = WeftDemoApplication.class, properties = {
        "weft.worker.enabled=false",
        "weft.api-key=top-secret",
        "weft.security.enabled=false",
        // The demo has spring-boot-starter-security on the classpath via the optional
        // security starter; exclude Boot's default chain to test the starter's own API-key mode.
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.security.oauth2.resource.servlet.OAuth2ResourceServerAutoConfiguration,"
                + "org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration",
        "spring.main.banner-mode=off"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ApiKeySecurityIT {

    private static final String BODY = """
            {"workflow":"refund-triage","input":{"orderId":"ORD-2087","amount":199,"message":"Please refund."}}
            """;

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestEnvironment.register(registry);
    }

    @BeforeEach
    void resetRunState() {
        // Integration test classes share one Testcontainers database for the JVM.
        jdbc.sql("TRUNCATE runs, demo_refunds, demo_remediations RESTART IDENTITY CASCADE").update();
    }

    @Test
    void mutationsRequireTheConfiguredKeyWhileReadsStayOpen() throws Exception {
        mvc.perform(post("/api/runs").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        mvc.perform(post("/api/runs").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("X-API-Key", "wrong-key"))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/api/runs").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("X-API-Key", "top-secret"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("RUNNING"));

        mvc.perform(post("/api/runs").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("Authorization", "Bearer top-secret"))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        mvc.perform(get("/api/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runsTotal").value(2));

        mvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-Id"));
    }
}
