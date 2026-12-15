package com.bookfriend.foundation.mockpay.support;

import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mysql.MySQLContainer;

public final class MockPayItSupport {

    public static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");
    private static final String EXTERNAL_URL = setting("MOCKPAY_IT_JDBC_URL", "");
    private static final boolean EXTERNAL = !EXTERNAL_URL.isBlank();
    private static final boolean DOCKER_AVAILABLE =
            EXTERNAL || DockerClientFactory.instance().isDockerAvailable();

    static {
        if (!EXTERNAL && DOCKER_AVAILABLE) {
            MYSQL.start();
        }
    }

    private MockPayItSupport() {
    }

    public static boolean dockerOrExternalAvailable() {
        return EXTERNAL || DOCKER_AVAILABLE;
    }

    public static void register(DynamicPropertyRegistry registry) {
        if (EXTERNAL) {
            registry.add("spring.datasource.url", () -> EXTERNAL_URL);
            registry.add("spring.datasource.username",
                    () -> setting("MOCKPAY_IT_DB_USER", "root"));
            registry.add("spring.datasource.password",
                    () -> setting("MOCKPAY_IT_DB_PASSWORD", ""));
            return;
        }
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    public static void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + description, interrupted);
            }
        }
        throw new AssertionError("timed out waiting for " + description);
    }

    public static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String setting(String name, String fallback) {
        String value = System.getProperty(name);
        if (value == null) {
            value = System.getenv(name);
        }
        return value == null ? fallback : value;
    }
}
