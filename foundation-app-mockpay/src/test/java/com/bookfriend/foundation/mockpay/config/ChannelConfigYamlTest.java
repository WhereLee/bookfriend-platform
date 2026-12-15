package com.bookfriend.foundation.mockpay.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

class ChannelConfigYamlTest {

    private static PropertySource<?> load(String name) throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load(name, new ClassPathResource(name));
        assertThat(sources).isNotEmpty();
        return sources.get(0);
    }

    @Test
    void baseYamlPinsPortFlywayAndChannelDefaults() throws Exception {
        PropertySource<?> yaml = load("application.yml");
        assertThat(String.valueOf(yaml.getProperty("server.port"))).isEqualTo("8091");
        assertThat(yaml.getProperty("spring.application.name")).isEqualTo("mock-payment");
        assertThat(yaml.getProperty("spring.flyway.locations"))
                .isEqualTo("classpath:db/mockpay-migration");
        assertThat(yaml.getProperty("spring.flyway.table"))
                .isEqualTo("flyway_schema_history_mockpay");
        assertThat(String.valueOf(yaml.getProperty("spring.flyway.baseline-on-migrate")))
                .isEqualTo("true");
        assertThat(String.valueOf(yaml.getProperty("spring.flyway.baseline-version")))
                .isEqualTo("0");
        assertThat(String.valueOf(yaml.getProperty("mybatis.configuration.arg-name-based-constructor-auto-mapping")))
                .isEqualTo("true");
        assertThat(yaml.getProperty("bookfriend.channel.api-secret"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CHANNEL_SECRET:"
                        + "dev-only-payment-channel-secret-change-me-0123456789abcdef}");
        assertThat(yaml.getProperty("bookfriend.channel.callback-secret"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CALLBACK_SECRET:"
                        + "dev-only-payment-callback-secret-change-me-0123456789abcdef}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.test-mode")))
                .isEqualTo("${BOOKFRIEND_MOCKPAY_TEST_MODE:false}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.max-skew-seconds")))
                .isEqualTo("300");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.callback.poll-ms")))
                .isEqualTo("200");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.callback.batch-size")))
                .isEqualTo("50");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.callback.lease-seconds")))
                .isEqualTo("30");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.callback.max-attempts")))
                .isEqualTo("${BOOKFRIEND_MOCKPAY_CALLBACK_MAX_ATTEMPTS:6}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.callback.retry-base-ms")))
                .isEqualTo("1000");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.callback.retry-max-ms")))
                .isEqualTo("30000");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.refund.auto-complete")))
                .isEqualTo("true");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.refund.completion-delay-ms")))
                .isEqualTo("1000");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.refund.completion-poll-ms")))
                .isEqualTo("300");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.payment.expire-poll-ms")))
                .isEqualTo("5000");
    }

    @Test
    void prodYamlHasNoDevSecretFallbacksAndDisablesTestMode() throws Exception {
        PropertySource<?> yaml = load("application-prod.yml");
        assertThat(yaml.getProperty("bookfriend.channel.api-secret"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CHANNEL_SECRET:}");
        assertThat(yaml.getProperty("bookfriend.channel.callback-secret"))
                .isEqualTo("${BOOKFRIEND_PAYMENT_CALLBACK_SECRET:}");
        assertThat(String.valueOf(yaml.getProperty("bookfriend.channel.test-mode")))
                .isEqualTo("false");
    }

    @Test
    void readinessProbesGateOnDatabase() throws Exception {
        PropertySource<?> yaml = load("application.yml");
        assertThat(String.valueOf(yaml.getProperty("management.endpoint.health.probes.enabled")))
                .isEqualTo("true");
        assertThat(yaml.getProperty("management.endpoint.health.group.liveness.include"))
                .isEqualTo("livenessState");
        assertThat(yaml.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,db");
        assertThat(yaml.getProperty("management.endpoint.health.show-details")).isNull();
        assertThat(yaml.getProperty("management.endpoints.web.exposure.include"))
                .isEqualTo("health,info,prometheus");
    }
}
