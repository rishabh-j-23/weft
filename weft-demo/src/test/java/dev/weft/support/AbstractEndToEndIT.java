package dev.weft.support;

import dev.weft.demo.WeftDemoApplication;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Full-stack tests: real HTTP API, real database, real polling workers, real
 * demo CRM/refund endpoints. Only the LLM provider is mocked.
 */
@SpringBootTest(classes = WeftDemoApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
        "weft.worker.enabled=true",
        "weft.worker.concurrency=6",
        "weft.worker.poll-interval-ms=25",
        "weft.worker.heartbeat-interval-ms=100",
        "weft.worker.reaper-interval-ms=100",
        "weft.worker.lease-duration-ms=5000",
        "weft.llm.provider=mock",
        "spring.main.banner-mode=off"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
// Spring Boot disables metrics export in tests unless this opt-in is present;
// without it /actuator/prometheus is not registered and the observability test is meaningless.
@AutoConfigureObservability
public abstract class AbstractEndToEndIT {

    @Autowired
    protected JdbcClient jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestEnvironment.register(registry);
    }

    @BeforeEach
    void resetRunState() {
        // A worker from the previous test may still be committing an in-flight step; TRUNCATE
        // needs an exclusive lock and can deadlock with that transition. PostgreSQL aborts
        // one side, so simply retry the cleanup briefly until in-flight work drains.
        for (int attempt = 1; ; attempt++) {
            try {
                jdbc.sql("TRUNCATE runs, demo_refunds, demo_remediations RESTART IDENTITY CASCADE").update();
                return;
            } catch (PessimisticLockingFailureException e) {
                if (attempt >= 40) {
                    throw e;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
