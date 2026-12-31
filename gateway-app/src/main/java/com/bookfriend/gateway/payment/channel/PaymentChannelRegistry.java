package com.bookfriend.gateway.payment.channel;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import java.util.List;
import org.springframework.stereotype.Component;

/** Resolves the configured {@link PaymentChannel} adapter; missing adapter fails with 503. */
@Component
public class PaymentChannelRegistry {

    private final List<PaymentChannel> channels;
    private final PaymentProperties properties;

    public PaymentChannelRegistry(List<PaymentChannel> channels, PaymentProperties properties) {
        this.channels = channels;
        this.properties = properties;
    }

    public PaymentChannel current() {
        if (!properties.isEnabled()) {
            throw new ApiException(ErrorCode.PAYMENT_CHANNEL_UNAVAILABLE, "支付功能未启用");
        }
        String wanted = properties.getChannel();
        for (PaymentChannel channel : channels) {
            if (channel.name().equals(wanted)) {
                return channel;
            }
        }
        throw new ApiException(ErrorCode.PAYMENT_CHANNEL_UNAVAILABLE, "支付渠道未装配: " + wanted);
    }
}
