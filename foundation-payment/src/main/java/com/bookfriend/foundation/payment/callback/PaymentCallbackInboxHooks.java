package com.bookfriend.foundation.payment.callback;

public interface PaymentCallbackInboxHooks {

    default void afterClaim(long callbackId, String leaseOwner) {
    }

    default void beforeApply(long callbackId) {
    }

    default void afterApply(long callbackId) {
    }
}
