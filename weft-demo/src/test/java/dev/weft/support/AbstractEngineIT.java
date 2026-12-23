package dev.weft.support;

import dev.weft.demo.WeftDemoApplication;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Engine-level tests drive StepLifecycleService and friends directly, so the
 * background worker loop is switched off. The HTTP server still starts because
 * the context is the real demo application.
 */
@SpringBootTest(classes = WeftDemoApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "weft.worker.enabled=false",
        "weft.worker.lease-duration-ms=400",
        "spring.main.banner-mode=off"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class AbstractEngineIT {

    @Autowired
    protected JdbcClient jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestEnvironment.register(registry);
    }

    @BeforeEach
    void resetRunState() {
        // Workflow rows survive so the WorkflowRegistrar's refund-triage stays registered.
        jdbc.sql("TRUNCATE runs, demo_refunds, demo_remediations RESTART IDENTITY CASCADE").update();
    }
}
