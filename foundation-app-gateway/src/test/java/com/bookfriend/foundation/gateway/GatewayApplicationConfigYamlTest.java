package com.bookfriend.foundation.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;


class GatewayApplicationConfigYamlTest {

    private static PropertySource<?> load(String name) throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load(name, new ClassPathResource(name));
        assertThat(sources).isNotEmpty();
        return sources.get(0);
    }

    @Test
    void baseYamlPinsTimezoneShutdownAndDevCorsDefault() throws Exception {
        PropertySource<?> yaml = load("application.yml");
        assertThat(yaml.getProperty("spring.jackson.time-zone")).isEqualTo("Asia/Shanghai");
        assertThat(yaml.getProperty("server.shutdown")).isEqualTo("graceful");
        assertThat(yaml.getProperty("spring.lifecycle.timeout-per-shutdown-phase")).isEqualTo("30s");
        assertThat(yaml.getProperty("bookfriend.gateway.cors.allowed-origins"))
                .isEqualTo("${BOOKFRIEND_GATEWAY_CORS_ALLOWED_ORIGINS:http://localhost:5173,http://127.0.0.1:5173}");
    }

    @Test
    void readinessProbesGateOnRedisOnly() throws Exception {
        PropertySource<?> yaml = load("application.yml");

        assertThat(String.valueOf(yaml.getProperty("management.endpoint.health.probes.enabled")))
                .isEqualTo("true");
        assertThat(yaml.getProperty("management.endpoint.health.group.liveness.include"))
                .isEqualTo("livenessState");
        assertThat(yaml.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,redis");

        assertThat(yaml.getProperty("management.endpoint.health.show-details")).isNull();
        assertThat(yaml.getProperty("spring.data.redis.host")).isEqualTo("${REDIS_HOST:redis}");
        assertThat(yaml.getProperty("spring.data.redis.port")).isEqualTo("${REDIS_PORT:6379}");
        assertThat(yaml.getProperty("spring.data.redis.connect-timeout"))
                .isEqualTo("${REDIS_CONNECT_TIMEOUT:400ms}");
        assertThat(yaml.getProperty("spring.data.redis.timeout"))
                .isEqualTo("${REDIS_TIMEOUT:400ms}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.redis-resilience.slow-threshold-ms")))
                .isEqualTo("${BOOKFRIEND_REDIS_SLOW_THRESHOLD_MS:300}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.redis-resilience.window-size")))
                .isEqualTo("${BOOKFRIEND_REDIS_WINDOW_SIZE:10}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.redis-resilience.failure-threshold")))
                .isEqualTo("${BOOKFRIEND_REDIS_FAILURE_THRESHOLD:5}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.redis-resilience.open-millis")))
                .isEqualTo("${BOOKFRIEND_REDIS_OPEN_MILLIS:10000}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.redis-resilience.max-concurrent")))
                .isEqualTo("${BOOKFRIEND_REDIS_MAX_CONCURRENT:32}");
    }

    @Test
    void prodYamlHasNoDevSecretOrCorsFallbacks() throws Exception {
        PropertySource<?> yaml = load("application-prod.yml");
        assertThat(yaml.getProperty("bookfriend.security.jwt-secret")).isEqualTo("${BOOKFRIEND_JWT_SECRET:}");
        assertThat(yaml.getProperty("bookfriend.gateway.context-secret"))
                .isEqualTo("${BOOKFRIEND_INTERNAL_AUTH_SECRET:}");
        assertThat(yaml.getProperty("bookfriend.gateway.cors.allowed-origins"))
                .isEqualTo("${BOOKFRIEND_GATEWAY_CORS_ALLOWED_ORIGINS:}");
    }
}
