package com.bookfriend.foundation.payment.channel;

import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class ChannelNotifyUrlResolver {

    private final String configured;
    private final Environment environment;

    public ChannelNotifyUrlResolver(
            Environment environment,
            @Value("${bookfriend.payment.channel.callback-url:}") String configured) {
        if (environment.matchesProfiles("prod") && (configured == null || configured.isBlank())) {
            throw new IllegalStateException(
                    "生产环境必须设置 BOOKFRIEND_PAYMENT_CALLBACK_URL，供 MOCK 支付渠道回调核心");
        }
        this.configured = configured == null ? "" : configured.trim();
        this.environment = environment;
    }

    public String resolve() {
        if (!configured.isEmpty()) {
            return configured;
        }
        String localPort = environment.getProperty("local.server.port");
        if (localPort != null && !localPort.isBlank()) {
            return "http://127.0.0.1:" + localPort + PaymentChannelProtocol.CALLBACK_PATH;
        }
        String serverPort = environment.getProperty("server.port", "8081");
        return "http://127.0.0.1:" + serverPort + PaymentChannelProtocol.CALLBACK_PATH;
    }
}
