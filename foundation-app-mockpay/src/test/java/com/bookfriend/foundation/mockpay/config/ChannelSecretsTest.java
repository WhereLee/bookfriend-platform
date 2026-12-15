package com.bookfriend.foundation.mockpay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class ChannelSecretsTest {

    private static final String API_SECRET = "prod-channel-secret-0123456789abcdef";
    private static final String CALLBACK_SECRET = "prod-callback-secret-0123456789abcdef";

    private static ChannelProperties properties(String api, String callback, boolean testMode) {
        ChannelProperties properties = new ChannelProperties();
        properties.setApiSecret(api);
        properties.setCallbackSecret(callback);
        properties.setTestMode(testMode);
        return properties;
    }

    private static MockEnvironment prod() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        return environment;
    }

    @Test
    void prodRejectsBlankSecrets() {
        assertThatThrownBy(() -> new ChannelSecrets(prod(), properties("", CALLBACK_SECRET, false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_PAYMENT_CHANNEL_SECRET")
                .hasMessageContaining("BOOKFRIEND_PAYMENT_CALLBACK_SECRET");
        assertThatThrownBy(() -> new ChannelSecrets(prod(), properties(API_SECRET, "", false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_PAYMENT_CALLBACK_SECRET");
        assertThatThrownBy(() -> new ChannelSecrets(prod(), properties(" ", "  ", false)))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"dev-secret", "change-me", "dev-only-0123456789", " ", "DEV-SECRET",
            "  dev-only-payment-channel-secret  "})
    void prodRejectsPlaceholderSecrets(String placeholder) {
        assertThatThrownBy(() -> new ChannelSecrets(prod(), properties(placeholder, CALLBACK_SECRET, false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_PAYMENT_CHANNEL_SECRET");
        assertThatThrownBy(() -> new ChannelSecrets(prod(), properties(API_SECRET, placeholder, false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_PAYMENT_CALLBACK_SECRET");
    }

    @Test
    void prodAcceptsStrongSecrets() {
        ChannelSecrets secrets = new ChannelSecrets(prod(),
                properties(API_SECRET, CALLBACK_SECRET, false));
        assertThat(secrets.apiSecret()).isEqualTo(API_SECRET);
        assertThat(secrets.callbackSecret()).isEqualTo(CALLBACK_SECRET);
    }

    @Test
    void prodRejectsTestMode() {
        assertThatThrownBy(() -> new ChannelSecrets(prod(),
                properties(API_SECRET, CALLBACK_SECRET, true)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("test-mode");
    }

    @Test
    void nonProdKeepsDevDefaultsAndAllowsTestMode() {
        MockEnvironment dev = new MockEnvironment();
        assertThatCode(() -> new ChannelSecrets(dev,
                properties("dev-only-payment-channel-secret", "dev-only-callback", true)))
                .doesNotThrowAnyException();
        ChannelSecrets secrets = new ChannelSecrets(dev,
                properties("dev-only-payment-channel-secret", "dev-only-callback", true));
        assertThat(secrets.apiSecret()).startsWith("dev-only");
        assertThat(secrets.callbackSecret()).isEqualTo("dev-only-callback");
    }
}
