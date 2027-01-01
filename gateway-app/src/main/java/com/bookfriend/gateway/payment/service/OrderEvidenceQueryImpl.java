package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import com.bookfriend.gateway.port.OrderEvidenceQuery;
import org.springframework.stereotype.Service;

/** Payment-owned adapter for {@link OrderEvidenceQuery}. */
@Service
public class OrderEvidenceQueryImpl implements OrderEvidenceQuery {

    private final PaymentOrderMapper orderMapper;
    private final RefundOrderMapper refundMapper;

    public OrderEvidenceQueryImpl(PaymentOrderMapper orderMapper, RefundOrderMapper refundMapper) {
        this.orderMapper = orderMapper;
        this.refundMapper = refundMapper;
    }

    @Override
    public OrderSnapshot findOrder(String orderNo) {
        PaymentOrderRow row = orderMapper.selectByOrderNo(orderNo);
        if (row == null) {
            return null;
        }
        return new OrderSnapshot(
                row.getOrderNo(),
                row.getUserId(),
                row.getProductType(),
                row.getProductCode(),
                row.getAmountFen(),
                row.getIncludedMicros(),
                row.getStatus(),
                row.getChannel(),
                row.getCreatedAt(),
                row.getPaidAt());
    }

    @Override
    public RefundSnapshot findActiveRefund(String orderNo) {
        return toSnapshot(refundMapper.selectActiveByOrderNo(orderNo));
    }

    @Override
    public RefundSnapshot findRefund(String refundNo) {
        return toSnapshot(refundMapper.selectByRefundNo(refundNo));
    }

    private static RefundSnapshot toSnapshot(RefundOrderRow row) {
        if (row == null) {
            return null;
        }
        return new RefundSnapshot(
                row.getRefundNo(), row.getAmountFen(), row.getStatus(), row.getReason(), row.getCreatedAt());
    }
}
