package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.port.PaymentOrderPort;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Payment-owned adapter for {@link PaymentOrderPort}. */
@Service
public class PaymentOrderPortImpl implements PaymentOrderPort {

    private final PaymentOrderMapper orderMapper;
    private final PaymentProperties properties;

    public PaymentOrderPortImpl(PaymentOrderMapper orderMapper, PaymentProperties properties) {
        this.orderMapper = orderMapper;
        this.properties = properties;
    }

    @Override
    public OrderView findLatestByIdempotencyKey(long userId, String idempotencyKey) {
        return view(orderMapper.selectLatestByIdempotencyKey(userId, idempotencyKey));
    }

    @Override
    public OrderView createOrder(NewOrder cmd) {
        PaymentOrderRow order = new PaymentOrderRow();
        order.setOrderNo("bfpay_" + Tokens.randomHex(13));
        order.setUserId(cmd.userId());
        order.setProductType(cmd.productType());
        order.setPurpose(cmd.purpose());
        order.setProductCode(cmd.productCode());
        order.setAmountFen(cmd.amountFen());
        order.setIncludedMicros(cmd.includedMicros());
        order.setStatus("CREATED");
        order.setChannel(properties.getChannel());
        order.setExpireAt(
                cmd.expireAt() != null ? cmd.expireAt() : cmd.now().plusSeconds(properties.getOrderExpireSeconds()));
        order.setIdempotencyKey(cmd.idempotencyKey());
        order.setCreatedAt(cmd.now());
        order.setUpdatedAt(cmd.now());
        orderMapper.insert(order);
        return view(order);
    }

    @Override
    public OrderView findByOrderNo(String orderNo) {
        return view(orderMapper.selectByOrderNo(orderNo));
    }

    @Override
    public OrderView findOpenRenewal(long userId, Instant now) {
        return view(orderMapper.selectOpenRenewal(userId, now));
    }

    @Override
    public void markPaying(String orderNo, String channelTradeNo, String payUrl, Instant now) {
        orderMapper.markPaying(orderNo, channelTradeNo, payUrl, now);
    }

    @Override
    public void closeOpenRenewals(long userId, Instant now) {
        orderMapper.closeOpenRenewals(userId, now);
    }

    private static OrderView view(PaymentOrderRow row) {
        if (row == null) {
            return null;
        }
        return new OrderView(
                row.getId(),
                row.getOrderNo(),
                row.getUserId(),
                row.getProductType(),
                row.getPurpose(),
                row.getProductCode(),
                row.getAmountFen(),
                row.getIncludedMicros(),
                row.getStatus(),
                row.getPayUrl(),
                row.getExpireAt(),
                row.getPaidAt(),
                row.getCreatedAt());
    }
}
