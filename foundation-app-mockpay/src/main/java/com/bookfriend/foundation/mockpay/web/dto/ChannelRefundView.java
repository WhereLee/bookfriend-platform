package com.bookfriend.foundation.mockpay.web.dto;

import com.bookfriend.foundation.mockpay.domain.ChannelRefund;
import java.time.LocalDateTime;

public record ChannelRefundView(
        String channelRefundNo,
        String merchantRefundNo,
        String channelPaymentNo,
        long amountCents,
        String status,
        String failReason,
        LocalDateTime completedAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {

    public static ChannelRefundView from(ChannelRefund refund) {
        return new ChannelRefundView(
                refund.channelRefundNo(),
                refund.merchantRefundNo(),
                refund.channelPaymentNo(),
                refund.amountCents(),
                refund.status().name(),
                refund.failReason(),
                refund.completedAt(),
                refund.createdAt(),
                refund.updatedAt());
    }
}
