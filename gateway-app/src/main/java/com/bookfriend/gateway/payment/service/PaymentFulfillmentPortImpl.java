package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.port.PaymentFulfillmentPort;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Payment-owned adapter for {@link PaymentFulfillmentPort}. */
@Service
public class PaymentFulfillmentPortImpl implements PaymentFulfillmentPort {

    private final PaymentFulfillmentService fulfillmentService;

    public PaymentFulfillmentPortImpl(PaymentFulfillmentService fulfillmentService) {
        this.fulfillmentService = fulfillmentService;
    }

    @Override
    public boolean onTradePaidFromQuery(
            String orderNo, String channelTradeNo, long amountFen, Instant paidAt, String source, String agreementNo) {
        return fulfillmentService.onTradePaidFromQuery(orderNo, channelTradeNo, amountFen, paidAt, source, agreementNo);
    }
}
