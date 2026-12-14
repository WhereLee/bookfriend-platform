package com.bookfriend.foundation.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.foundation.core.internal.InternalHmacFilter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.mock.env.MockEnvironment;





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
}
