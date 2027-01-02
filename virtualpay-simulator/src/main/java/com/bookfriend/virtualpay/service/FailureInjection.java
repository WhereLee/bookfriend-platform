package com.bookfriend.virtualpay.service;

import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

/**
 * PAY-13: explicit channel failure-injection switches for local/demo testing. The REST control
 * endpoint is only exposed when {@code bf.virtualpay.sim-control-enabled=true} (never in prod).
 */
@Component
public class FailureInjection {

    private final AtomicBoolean refundFail = new AtomicBoolean(false);
    private final AtomicBoolean debitFail = new AtomicBoolean(false);

    public boolean refundFail() {
        return refundFail.get();
    }

    public boolean debitFail() {
        return debitFail.get();
    }

    public void setRefundFail(boolean value) {
        refundFail.set(value);
    }

    public void setDebitFail(boolean value) {
        debitFail.set(value);
    }
}
