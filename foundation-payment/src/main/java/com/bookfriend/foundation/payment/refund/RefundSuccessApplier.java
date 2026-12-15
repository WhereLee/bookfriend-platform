package com.bookfriend.foundation.payment.refund;

import com.bookfriend.foundation.payment.domain.Refund;
import java.time.LocalDateTime;

public interface RefundSuccessApplier {

    Refund applyRefundSuccess(String refundNo, String channelRefundNo, LocalDateTime completedAt,
                              LocalDateTime now);
}
