package com.bookfriend.gateway.port;

/**
 * Wallet operations needed by payment refunds (wallet implements): lock the wallet row inside the
 * caller's transaction and post the two refund credit reversals through the ledger.
 */
public interface WalletRefundPort {

    /** Locks the wallet row for the current transaction; {@code null} when the user has no wallet. */
    WalletEvidenceQuery.WalletSnapshot lockForUpdate(long userId);

    void refundSubscriptionCredit(long userId, long amountMicros, String orderNo, String refundNo);

    void refundPackCredit(long userId, long amountMicros, String orderNo, String refundNo);
}
