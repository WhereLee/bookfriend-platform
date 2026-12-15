package com.bookfriend.foundation.mockpay.config;

import com.bookfriend.foundation.common.security.DevSecrets;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class ChannelSecrets {

    private final String apiSecret;
    private final String callbackSecret;

    public ChannelSecrets(Environment environment, ChannelProperties properties) {
        String api = properties.getApiSecret() == null ? "" : properties.getApiSecret();
        String callback = properties.getCallbackSecret() == null ? "" : properties.getCallbackSecret();
        if (environment.matchesProfiles("prod")) {
            if (DevSecrets.isPlaceholder(api) || DevSecrets.isPlaceholder(callback)) {
                throw new IllegalStateException(
                        "生产环境必须设置 BOOKFRIEND_PAYMENT_CHANNEL_SECRET 与 "
                                + "BOOKFRIEND_PAYMENT_CALLBACK_SECRET，禁止使用空白或开发占位值"
                                + "（dev-secret/change-me/dev-only*）");
            }
            if (properties.isTestMode()) {
                throw new IllegalStateException(
                        "生产环境禁止开启 bookfriend.channel.test-mode 测试控制接口");
            }
        }
        this.apiSecret = api;
        this.callbackSecret = callback;
    }

    public String apiSecret() {
        return apiSecret;
    }

    public String callbackSecret() {
        return callbackSecret;
    }
}
