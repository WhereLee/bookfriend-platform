package com.bookfriend.foundation.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;





class ProdProfileFailFastTest {

    private static final String DEV_DEFAULT_SECRET = "dev-only-jwt-secret-change-me-0123456789abcdef";
    private static final String PROD_SECRET = "prod-secret-0123456789abcdef0123456789abcdef";
    private static final String PROD_ORIGIN = "https://app.bookfriend.example.com";

    private static ApplicationContextRunner prodRunner() {
        return new ApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("prod"));
    }

    @Test
    void contextStartupFailsWhenProdAndJwtSecretIsDevDefault() {
        prodRunner()
                .withUserConfiguration(GatewaySecurityConfig.class)
                .withPropertyValues(
                        "bookfriend.security.jwt-secret=" + DEV_DEFAULT_SECRET,
                        "bookfriend.gateway.cors.allowed-origins=" + PROD_ORIGIN)
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable root = NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(root).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("BOOKFRIEND_JWT_SECRET");
                });
    }

    @Test
    void contextStartupFailsWhenProdAndCorsOriginsEmpty() {
        prodRunner()
                .withUserConfiguration(GatewaySecurityConfig.class)
                .withPropertyValues(
                        "bookfriend.security.jwt-secret=" + PROD_SECRET,
                        "bookfriend.gateway.cors.allowed-origins=")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable root = NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(root).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("allowed-origins");
                });
    }




    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"dev-secret", "change-me",
            " ", "   ", "dev-only-0123456789", "", "  change-me  ",
            "DEV-SECRET", "Change-Me", "DEV-ONLY-0123456789", "  Dev-Secret  "})
    void gatewayFailsWhenProdAndJwtSecretIsPublicDevPlaceholder(String secret) {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new GatewaySecurityConfig(prod, secret, PROD_ORIGIN))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_JWT_SECRET")
                .hasMessageContaining("dev-secret")
                .hasMessageContaining("change-me")
                .hasMessageContaining("dev-only*");
    }

    @Test
    void gatewayFailsWhenProdAndJwtSecretIsNull() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new GatewaySecurityConfig(prod, null, PROD_ORIGIN))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_JWT_SECRET");
    }

    @Test
    void gatewayPassesStrongJwtSecretInProd() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatCode(() -> new GatewaySecurityConfig(prod, PROD_SECRET, PROD_ORIGIN))
                .doesNotThrowAnyException();
    }

    @Test
    void gatewayKeepsPublicDevJwtValuesOutsideProd() {
        MockEnvironment dev = new MockEnvironment();
        assertThatCode(() -> new GatewaySecurityConfig(dev, "dev-secret",
                GatewaySecurityConfig.DEFAULT_ALLOWED_ORIGINS)).doesNotThrowAnyException();
        assertThatCode(() -> new GatewaySecurityConfig(dev, "change-me",
                GatewaySecurityConfig.DEFAULT_ALLOWED_ORIGINS)).doesNotThrowAnyException();

        assertThatCode(() -> new GatewaySecurityConfig(dev, "DEV-SECRET",
                GatewaySecurityConfig.DEFAULT_ALLOWED_ORIGINS)).doesNotThrowAnyException();
        assertThatCode(() -> new GatewaySecurityConfig(dev, "Change-Me",
                GatewaySecurityConfig.DEFAULT_ALLOWED_ORIGINS)).doesNotThrowAnyException();
    }

    @Test
    void contextStartupFailsWhenProdAndInternalSecretMissing() {
        prodRunner()
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                .withUserConfiguration(CoreInternalClient.class)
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
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                .withUserConfiguration(CoreInternalClient.class)
                .withPropertyValues("bookfriend.gateway.context-secret=" + PROD_SECRET)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(CoreInternalClient.class);
                });
    }

    @Test
    void muxHandlerFailsWhenProdAndInternalSecretMissing() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        CoreInternalClient client = new CoreInternalClient(JsonMapper.builder().build(),
                new MockEnvironment(), "http://commerce-core:8081", "dev-secret");
        assertThatThrownBy(() -> new MuxProxyHandler(JsonMapper.builder().build(), client,
                new SimpleMeterRegistry(), prod, "http://python-ai:8000", "", "", 30))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_INTERNAL_AUTH_SECRET");
    }

    @Test
    void muxHandlerPassesGuardWhenProdAndSecretProvided() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        CoreInternalClient client = new CoreInternalClient(JsonMapper.builder().build(),
                new MockEnvironment(), "http://commerce-core:8081", PROD_SECRET);
        assertThatCode(() -> new MuxProxyHandler(JsonMapper.builder().build(), client,
                new SimpleMeterRegistry(), prod, "http://python-ai:8000", "", PROD_SECRET, 30))
                .doesNotThrowAnyException();
    }

    @Test
    void internalClientKeepsDirectPassOutsideProd() {
        MockEnvironment dev = new MockEnvironment();
        assertThatCode(() -> new CoreInternalClient(JsonMapper.builder().build(), dev,
                "http://commerce-core:8081", "")).doesNotThrowAnyException();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"dev-secret", "change-me",
            "dev-only-0123456789", "  ",
            "DEV-SECRET", "Change-Me", "DEV-ONLY-0123456789", "  Dev-Secret  "})
    void internalClientFailsWhenProdAndSecretIsPublicDevPlaceholder(String secret) {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new CoreInternalClient(JsonMapper.builder().build(), prod,
                "http://commerce-core:8081", secret))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_INTERNAL_AUTH_SECRET")
                .hasMessageContaining("dev-secret");
    }

    @Test
    void muxHandlerFailsWhenProdAndSecretIsPublicDevSecret() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        CoreInternalClient client = new CoreInternalClient(JsonMapper.builder().build(),
                new MockEnvironment(), "http://commerce-core:8081", PROD_SECRET);
        assertThatThrownBy(() -> new MuxProxyHandler(JsonMapper.builder().build(), client,
                new SimpleMeterRegistry(), prod, "http://python-ai:8000", "", "dev-secret", 30))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_INTERNAL_AUTH_SECRET");

        assertThatThrownBy(() -> new MuxProxyHandler(JsonMapper.builder().build(), client,
                new SimpleMeterRegistry(), prod, "http://python-ai:8000", "", "DEV-SECRET", 30))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_INTERNAL_AUTH_SECRET");
    }

    @Test
    void internalClientKeepsPublicDevSecretOutsideProd() {
        MockEnvironment dev = new MockEnvironment();
        assertThatCode(() -> new CoreInternalClient(JsonMapper.builder().build(), dev,
                "http://commerce-core:8081", "dev-secret")).doesNotThrowAnyException();

        assertThatCode(() -> new CoreInternalClient(JsonMapper.builder().build(), dev,
                "http://commerce-core:8081", "DEV-SECRET")).doesNotThrowAnyException();
    }
}
