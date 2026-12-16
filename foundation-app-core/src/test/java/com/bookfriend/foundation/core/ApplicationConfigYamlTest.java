package com.bookfriend.foundation.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;


class ApplicationConfigYamlTest {

    private static PropertySource<?> load(String name) throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load(name, new ClassPathResource(name));
        assertThat(sources).isNotEmpty();
        return sources.get(0);
    }

    @Test
    void baseYamlPinsShanghaiTimezoneAndGracefulShutdown() throws Exception {
        PropertySource<?> yaml = load("application.yml");
        assertThat(yaml.getProperty("spring.jackson.time-zone")).isEqualTo("Asia/Shanghai");
        assertThat(yaml.getProperty("server.shutdown")).isEqualTo("graceful");
        assertThat(yaml.getProperty("spring.lifecycle.timeout-per-shutdown-phase")).isEqualTo("30s");

        assertThat(yaml.getProperty("server.forward-headers-strategy")).isEqualTo("framework");
    }

    @Test
    void prodYamlHasNoDevSecretFallbacks() throws Exception {
        PropertySource<?> yaml = load("application-prod.yml");
        assertThat(yaml.getProperty("bookfriend.security.jwt-secret")).isEqualTo("${BOOKFRIEND_JWT_SECRET:}");
        assertThat(yaml.getProperty("bookfriend.internal.secret"))
                .isEqualTo("${BOOKFRIEND_INTERNAL_AUTH_SECRET:}");
        assertThat(yaml.getProperty("bookfriend.payment.mock-callback.secret"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CALLBACK_SECRET:}");
        assertThat(yaml.getProperty("bookfriend.payment.channel.secret"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CHANNEL_SECRET:}");
        assertThat(yaml.getProperty("bookfriend.payment.channel.callback-url"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CALLBACK_URL:}");
    }

    @Test
    void baseYamlWiresPaymentChannelCallbackRefundAndReconSettings() throws Exception {
        PropertySource<?> yaml = load("application.yml");
        assertThat(yaml.getProperty("bookfriend.payment.channel.mode"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CHANNEL_MODE:http}");
        assertThat(yaml.getProperty("bookfriend.payment.channel.base-url"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CHANNEL_BASE_URL:http://mock-payment:8091}");
        assertThat(yaml.getProperty("bookfriend.payment.channel.secret"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CHANNEL_SECRET:"
                        + "dev-only-payment-channel-secret-change-me-0123456789abcdef}");
        assertThat(yaml.getProperty("bookfriend.payment.channel.callback-url"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CALLBACK_URL:}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.payment.callback-wait-ms")))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CALLBACK_WAIT_MS:2000}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.payment.callback.poll-ms")))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CALLBACK_POLL_MS:250}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.payment.callback.max-attempts")))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CALLBACK_MAX_ATTEMPTS:5}");
        assertThat(String.valueOf(
                yaml.getProperty("bookfriend.payment.channel-sync.poll-ms")))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CHANNEL_SYNC_POLL_MS:5000}");
        assertThat(String.valueOf(
                yaml.getProperty("bookfriend.payment.refund.dispatch-poll-ms")))
                .isEqualTo("${BOOKFRIEND_REFUND_DISPATCH_POLL_MS:1000}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.payment.refund.query-poll-ms")))
                .isEqualTo("${BOOKFRIEND_REFUND_QUERY_POLL_MS:1000}");
        assertThat(String.valueOf(
                yaml.getProperty("bookfriend.payment.refund.query-interval-ms")))
                .isEqualTo("${BOOKFRIEND_REFUND_QUERY_INTERVAL_MS:2000}");
        assertThat(yaml.getProperty("bookfriend.mockpay-recon.cron"))
                .isEqualTo("${BOOKFRIEND_MOCKPAY_RECON_CRON:0 30 2 * * *}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.mockpay-recon.lookback-hours")))
                .isEqualTo("${BOOKFRIEND_MOCKPAY_RECON_LOOKBACK_HOURS:24}");
        assertThat(yaml.getProperty("bookfriend.mockpay-recon.legacy-cutoff"))
                .isEqualTo("${BOOKFRIEND_MOCKPAY_RECON_LEGACY_CUTOFF:}");
    }

    @Test
    void readinessProbesGateOnMysqlAndRedisOnly() throws Exception {
        PropertySource<?> yaml = load("application.yml");

        assertThat(String.valueOf(yaml.getProperty("management.endpoint.health.probes.enabled")))
                .isEqualTo("true");
        assertThat(yaml.getProperty("management.endpoint.health.group.liveness.include"))
                .isEqualTo("livenessState");
        assertThat(yaml.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,db,redis");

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
    void redisHostAndPortBindToLettuceConnectionFactory() {

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.host=redis-test", "spring.data.redis.port=6380")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    DataRedisProperties properties = context.getBean(DataRedisProperties.class);
                    assertThat(properties.getHost()).isEqualTo("redis-test");
                    assertThat(properties.getPort()).isEqualTo(6380);
                    LettuceConnectionFactory factory =
                            context.getBean(LettuceConnectionFactory.class);
                    assertThat(factory.getHostName()).isEqualTo("redis-test");
                    assertThat(factory.getPort()).isEqualTo(6380);
                });
    }

    @Test
    void jacksonTimeZonePropertyBinds() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .withPropertyValues("spring.jackson.time-zone=Asia/Shanghai")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JacksonProperties properties = context.getBean(JacksonProperties.class);
                    assertThat(properties.getTimeZone().getID()).isEqualTo("Asia/Shanghai");
                });
    }
}
