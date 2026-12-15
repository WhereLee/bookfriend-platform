package com.bookfriend.foundation.mockpay.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class ChannelPropertiesTest {

    @Configuration
    @EnableConfigurationProperties(ChannelProperties.class)
    static class PropsConfiguration {
    }

    @Test
    void bindsAllChannelProperties() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropsConfiguration.class)
                .withPropertyValues(
                        "bookfriend.channel.api-secret=api-secret",
                        "bookfriend.channel.callback-secret=callback-secret",
                        "bookfriend.channel.max-skew-seconds=120",
                        "bookfriend.channel.pay-url-base=http://mock-payment:9999/",
                        "bookfriend.channel.test-mode=true",
                        "bookfriend.channel.callback.poll-ms=50",
                        "bookfriend.channel.callback.batch-size=7",
                        "bookfriend.channel.callback.lease-seconds=5",
                        "bookfriend.channel.callback.max-attempts=3",
                        "bookfriend.channel.callback.retry-base-ms=100",
                        "bookfriend.channel.callback.retry-max-ms=900",
                        "bookfriend.channel.callback.connect-timeout-ms=500",
                        "bookfriend.channel.callback.read-timeout-ms=800",
                        "bookfriend.channel.refund.auto-complete=false",
                        "bookfriend.channel.refund.completion-delay-ms=20",
                        "bookfriend.channel.nonce.ttl-seconds=30")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ChannelProperties properties = context.getBean(ChannelProperties.class);
                    assertThat(properties.getApiSecret()).isEqualTo("api-secret");
                    assertThat(properties.getCallbackSecret()).isEqualTo("callback-secret");
                    assertThat(properties.getMaxSkewSeconds()).isEqualTo(120);
                    assertThat(properties.getPayUrlBase()).isEqualTo("http://mock-payment:9999/");
                    assertThat(properties.isTestMode()).isTrue();
                    assertThat(properties.getCallback().getBatchSize()).isEqualTo(7);
                    assertThat(properties.getCallback().getLeaseSeconds()).isEqualTo(5);
                    assertThat(properties.getCallback().getMaxAttempts()).isEqualTo(3);
                    assertThat(properties.getCallback().getRetryBaseMs()).isEqualTo(100);
                    assertThat(properties.getCallback().getRetryMaxMs()).isEqualTo(900);
                    assertThat(properties.getCallback().getConnectTimeoutMs()).isEqualTo(500);
                    assertThat(properties.getCallback().getReadTimeoutMs()).isEqualTo(800);
                    assertThat(properties.getRefund().isAutoComplete()).isFalse();
                    assertThat(properties.getRefund().getCompletionDelayMs()).isEqualTo(20);
                    assertThat(properties.getNonce().getTtlSeconds()).isEqualTo(30);
                });
    }

    @Test
    void defaultsMatchContractWhenPropertiesAbsent() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropsConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ChannelProperties properties = context.getBean(ChannelProperties.class);
                    assertThat(properties.getMaxSkewSeconds()).isEqualTo(300);
                    assertThat(properties.getPayUrlBase()).isEqualTo("http://mock-payment:8091");
                    assertThat(properties.isTestMode()).isFalse();
                    assertThat(properties.getCallback().getBatchSize()).isEqualTo(50);
                    assertThat(properties.getCallback().getLeaseSeconds()).isEqualTo(30);
                    assertThat(properties.getCallback().getMaxAttempts()).isEqualTo(6);
                    assertThat(properties.getCallback().getRetryBaseMs()).isEqualTo(1000);
                    assertThat(properties.getCallback().getRetryMaxMs()).isEqualTo(30000);
                    assertThat(properties.getCallback().getConnectTimeoutMs()).isEqualTo(2000);
                    assertThat(properties.getCallback().getReadTimeoutMs()).isEqualTo(5000);
                    assertThat(properties.getRefund().isAutoComplete()).isTrue();
                    assertThat(properties.getRefund().getCompletionDelayMs()).isEqualTo(1000);
                    assertThat(properties.getNonce().getTtlSeconds()).isEqualTo(600);
                });
    }
}
