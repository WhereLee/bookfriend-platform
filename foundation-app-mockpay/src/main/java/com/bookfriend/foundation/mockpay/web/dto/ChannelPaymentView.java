package com.bookfriend.foundation.mockpay.web.dto;

import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import java.time.LocalDateTime;

public record ChannelPaymentView(
        String channelPaymentNo,
        String merchantPaymentNo,
        long amountCents,
        String status,
        String payUrl,
        LocalDateTime expireAt,
        String externalTxnId,
        LocalDateTime paidAt,
        String failReason,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {

    public static ChannelPaymentView from(ChannelPayment payment) {
        return new ChannelPaymentView(
                payment.channelPaymentNo(),
                payment.merchantPaymentNo(),
                payment.amountCents(),
                payment.status().name(),
                payment.payUrl(),
                payment.expireAt(),
                payment.externalTxnId(),
                payment.paidAt(),
                payment.failReason(),
                payment.createdAt(),
                payment.updatedAt());
    }
}
