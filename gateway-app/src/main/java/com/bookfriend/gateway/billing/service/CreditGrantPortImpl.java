package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.CreditGrantMapper;
import com.bookfriend.gateway.billing.model.CreditGrantRow;
import com.bookfriend.gateway.port.CreditGrantPort;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Billing-owned adapter for {@link CreditGrantPort}. */
@Service
public class CreditGrantPortImpl implements CreditGrantPort {

    private final CreditGrantMapper creditGrantMapper;

    public CreditGrantPortImpl(CreditGrantMapper creditGrantMapper) {
        this.creditGrantMapper = creditGrantMapper;
    }

    @Override
    public GrantSnapshot findGrantForPaymentForUpdate(String orderNo) {
        CreditGrantRow row = creditGrantMapper.selectByIdempotencyKeyForUpdate("pay:" + orderNo);
        if (row == null) {
            return null;
        }
        return new GrantSnapshot(
                row.getId(), row.getBucket(), row.getAmountMicros(), row.getRemainingMicros(), row.getRefundedAt());
    }

    @Override
    public void markRefunded(long grantId, String refundNo, Instant now) {
        creditGrantMapper.markRefunded(grantId, refundNo, now);
    }
}
