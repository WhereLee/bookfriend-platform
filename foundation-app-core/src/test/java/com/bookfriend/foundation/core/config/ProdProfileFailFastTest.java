package com.bookfriend.foundation.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.foundation.core.internal.InternalHmacFilter;
import com.bookfriend.foundation.payment.channel.ChannelNotifyUrlResolver;
import com.bookfriend.foundation.payment.channel.HttpMockPaymentChannelClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;





class ProdProfileFailFastTest {

    private static final String DEV_DEFAULT_SECRET = "dev-only-jwt-secret-change-me-0123456789abcdef";
    private static final String PROD_SECRET = "prod-secret-0123456789abcdef0123456789abcdef";

    private static ApplicationContextRunner prodRunner() {
        return new ApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("prod"));
    }

    @Test
    void contextStartupFailsWhenProdAndJwtSecretIsDevDefault() {
        prodRunner()
                .withUserConfiguration(SecurityConfig.class)
                .withPropertyValues("bookfriend.security.jwt-secret=" + DEV_DEFAULT_SECRET)
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable root = NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(root).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("BOOKFRIEND_JWT_SECRET");
                });
    }

    @Test
    void contextStartupFailsWhenProdAndJwtSecretBlank() {
        prodRunner()
                .withUserConfiguration(SecurityConfig.class)
                .withPropertyValues("bookfriend.security.jwt-secret=")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable root = NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(root).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("BOOKFRIEND_JWT_SECRET");
                });
    }

    @Test
    void securityConfigGuardPassesWhenProdAndSecretProvided() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatCode(() -> new SecurityConfig(prod, PROD_SECRET)).doesNotThrowAnyException();
    }

    @Test
    void securityConfigKeepsDevDefaultsOutsideProd() {
        MockEnvironment dev = new MockEnvironment();
        assertThatCode(() -> new SecurityConfig(dev, DEV_DEFAULT_SECRET)).doesNotThrowAnyException();
        assertThatCode(() -> new SecurityConfig(dev, "")).doesNotThrowAnyException();
    }




    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"dev-secret", "change-me",
            " ", "   ", "dev-only-0123456789", "", "  dev-secret  ",
            "DEV-SECRET", "Change-Me", "DEV-ONLY-0123456789", "  Dev-Secret  "})
    void securityConfigRejectsPublicDevPlaceholdersInProd(String secret) {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new SecurityConfig(prod, secret))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_JWT_SECRET")
                .hasMessageContaining("dev-secret")
                .hasMessageContaining("change-me")
                .hasMessageContaining("dev-only*");
    }

    @Test
    void securityConfigRejectsNullSecretInProd() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new SecurityConfig(prod, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_JWT_SECRET");
    }

    @Test
    void securityConfigPassesStrongSecretInProd() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatCode(() -> new SecurityConfig(prod, PROD_SECRET)).doesNotThrowAnyException();
    }

    @Test
    void securityConfigKeepsPublicDevValuesOutsideProd() {
        MockEnvironment dev = new MockEnvironment();
        assertThatCode(() -> new SecurityConfig(dev, "dev-secret")).doesNotThrowAnyException();
        assertThatCode(() -> new SecurityConfig(dev, "change-me")).doesNotThrowAnyException();
        assertThatCode(() -> new SecurityConfig(dev, null)).doesNotThrowAnyException();

        assertThatCode(() -> new SecurityConfig(dev, "DEV-SECRET")).doesNotThrowAnyException();
        assertThatCode(() -> new SecurityConfig(dev, "Change-Me")).doesNotThrowAnyException();
        assertThatCode(() -> new SecurityConfig(dev, "DEV-ONLY-0123456789"))
                .doesNotThrowAnyException();
    }

    @Test
    void contextStartupFailsWhenProdAndInternalSecretMissing() {
        prodRunner()
                .withUserConfiguration(InternalHmacFilter.class)
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable root = NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(root).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("BOOKFRIEND_INTERNAL_AUTH_SECRET");
                });
    }

    @Test
    void contextStartsWithInternalSecretInProd() {
        prodRunner()
                .withUserConfiguration(InternalHmacFilter.class)
                .withPropertyValues("bookfriend.internal.secret=" + PROD_SECRET)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(InternalHmacFilter.class);
                });
    }

    @Test
    void internalFilterKeepsDirectPassOutsideProd() {
        MockEnvironment dev = new MockEnvironment();
        assertThatCode(() -> new InternalHmacFilter("", dev)).doesNotThrowAnyException();
    }

    private static ApplicationContextRunner httpChannelRunner() {
        return prodRunner()
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(Clock.class, Clock::systemUTC)
                .withUserConfiguration(HttpMockPaymentChannelClient.class);
    }

    @Test
    void channelNotifyUrlResolverFailsFastInProdWithoutCallbackUrl() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new ChannelNotifyUrlResolver(prod, ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_PAYMENT_CALLBACK_URL");
        assertThatThrownBy(() -> new ChannelNotifyUrlResolver(prod, "   "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_PAYMENT_CALLBACK_URL");
        assertThatThrownBy(() -> new ChannelNotifyUrlResolver(prod, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_PAYMENT_CALLBACK_URL");

        MockEnvironment dev = new MockEnvironment();
        assertThat(new ChannelNotifyUrlResolver(dev, "").resolve())
                .isEqualTo("http://127.0.0.1:8081/api/payments/mock/callback");
        MockEnvironment local = new MockEnvironment();
        local.setProperty("local.server.port", "18081");
        assertThat(new ChannelNotifyUrlResolver(local, "").resolve())
                .isEqualTo("http://127.0.0.1:18081/api/payments/mock/callback");
        assertThat(new ChannelNotifyUrlResolver(dev,
                "http://commerce-core:8081/api/payments/mock/callback").resolve())
                .isEqualTo("http://commerce-core:8081/api/payments/mock/callback");
    }

    @Test
    void httpChannelClientFailsFastInProdWithoutUsableChannelSecret() {
        for (String secret : List.of("", "dev-only-payment-channel-secret-change-me-0123456789abcdef",
                "dev-secret", "change-me", "DEV-ONLY-0123456789")) {
            httpChannelRunner()
                    .withPropertyValues("bookfriend.payment.channel.secret=" + secret)
                    .run(context -> {
                        assertThat(context).hasFailed();
                        Throwable root = NestedExceptionUtils.getMostSpecificCause(
                                context.getStartupFailure());
                        assertThat(root).isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("BOOKFRIEND_PAYMENT_CHANNEL_SECRET");
                    });
        }
    }

    @Test
    void httpChannelClientStartsInProdWithStrongChannelSecret() {
        httpChannelRunner()
                .withPropertyValues("bookfriend.payment.channel.secret=" + PROD_SECRET)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(HttpMockPaymentChannelClient.class);
                });
    }

    @Test
    void httpChannelClientKeepsDevDefaultsOutsideProd() {
        new ApplicationContextRunner()
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(Clock.class, Clock::systemUTC)
                .withUserConfiguration(HttpMockPaymentChannelClient.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(HttpMockPaymentChannelClient.class);
                });
    }

    @Test
    void httpChannelClientIsAbsentInInProcessMode() {
        new ApplicationContextRunner()
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(Clock.class, Clock::systemUTC)
                .withUserConfiguration(HttpMockPaymentChannelClient.class)
                .withPropertyValues("bookfriend.payment.channel.mode=inprocess")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(HttpMockPaymentChannelClient.class);
                });
    }
}
