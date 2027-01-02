package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.channel.PaymentChannelException;
import com.bookfriend.gateway.payment.channel.PaymentChannelRegistry;
import com.bookfriend.gateway.payment.channel.VirtualPayChannel;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.port.PaymentChannelFailure;
import com.bookfriend.gateway.port.PaymentGateway;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Payment-owned adapter for {@link PaymentGateway}: owns channel selection and notify URL. */
@Service
public class PaymentGatewayImpl implements PaymentGateway {

    private final PaymentChannelRegistry channelRegistry;
    private final PaymentProperties properties;

    public PaymentGatewayImpl(PaymentChannelRegistry channelRegistry, PaymentProperties properties) {
        this.channelRegistry = channelRegistry;
        this.properties = properties;
    }

    @Override
    public Prepay prepay(String orderNo, long amountFen, String subject, Instant expireAt, String outUserId) {
        try {
            PaymentChannel.PrepayResult result = channelRegistry
                    .current()
                    .prepay(new PaymentChannel.PrepayCommand(
                            orderNo, amountFen, subject, notifyUrl(), expireAt, outUserId));
            return new Prepay(result.channelTradeNo(), result.payUrl());
        } catch (PaymentChannelException e) {
            throw failure(e);
        }
    }

    @Override
    public Debit autoDebit(String orderNo, String agreementNo, long amountFen, String subject) {
        try {
            PaymentChannel.DebitResult result = channelRegistry
                    .current()
                    .autoDebit(new PaymentChannel.DebitCommand(orderNo, agreementNo, amountFen, subject, notifyUrl()));
            return new Debit(result.channelTradeNo(), result.status());
        } catch (PaymentChannelException e) {
            throw failure(e);
        }
    }

    @Override
    public void cancelAgreement(String agreementNo) {
        try {
            channelRegistry.current().cancelAgreement(agreementNo);
        } catch (PaymentChannelException e) {
            throw failure(e);
        }
    }

    private String notifyUrl() {
        return properties.getPublicBaseUrl() + VirtualPayChannel.WEBHOOK_PATH;
    }

    private static PaymentChannelFailure failure(PaymentChannelException e) {
        return new PaymentChannelFailure(e.code(), e.getMessage(), e.unavailable());
    }
}
