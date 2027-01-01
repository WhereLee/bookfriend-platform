package com.bookfriend.gateway.port;

/** Post-settlement billing alerts (low balance / quota warning), implemented by notify. */
public interface BillingAlertNotifier {

    void maybeLowBalance(long userId);

    void maybeQuotaWarn(long userId);
}
