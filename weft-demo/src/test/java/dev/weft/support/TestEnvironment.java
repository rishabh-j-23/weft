package dev.weft.support;

import java.io.IOException;
import java.net.ServerSocket;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One PostgreSQL container and one free TCP port shared by every integration test
 * context in this JVM. The container uses the same image as docker-compose.yml.
 */
public final class TestEnvironment {

    public static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("weft")
                    .withUsername("weft")
                    .withPassword("weft");

    public static final int APP_PORT = findFreePort();

    static {
        POSTGRES.start();
    }

    private TestEnvironment() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("server.port", () -> APP_PORT);
        registry.add("weft.base-url", () -> "http://localhost:" + APP_PORT);
    }

    private static int findFreePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("No free TCP port available for integration tests", e);
        }
    }
}
