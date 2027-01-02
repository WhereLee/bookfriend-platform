package com.bookfriend.gateway.port;

import java.time.Instant;

/**
 * Payment-channel operations needed by billing flows (implemented by payment): prepay an existing
 * order, debit a signed auto-renew agreement and cancel an agreement. Channel failures are raised
 * as {@link PaymentChannelFailure}; the notify URL and credentials stay inside payment.
 */
public interface PaymentGateway {

    Prepay prepay(String orderNo, long amountFen, String subject, Instant expireAt, String outUserId);

    Debit autoDebit(String orderNo, String agreementNo, long amountFen, String subject);

    void cancelAgreement(String agreementNo);

    record Prepay(String channelTradeNo, String payUrl) {}

    record Debit(String channelTradeNo, String status) {}
}
