package com.bookfriend.foundation.payment.callback;

import com.bookfriend.foundation.payment.service.PaymentExceptions;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentCallbackNonceService {

    private final PaymentCallbackNonceMapper nonces;
    private final Clock clock;
    private final long maxSkewSeconds;

    public PaymentCallbackNonceService(
            PaymentCallbackNonceMapper nonces, Clock clock,
            @Value("${bookfriend.payment.mock-callback.max-skew-seconds:300}") long maxSkewSeconds) {
        this.nonces = nonces;
        this.clock = clock;
        this.maxSkewSeconds = Math.max(0L, maxSkewSeconds);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void consume(String nonce, long timestampEpochSeconds) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime expiresAt = LocalDateTime.ofInstant(
                Instant.ofEpochSecond(timestampEpochSeconds).plusSeconds(maxSkewSeconds),
                clock.getZone());
        try {
            nonces.insert(nonce, expiresAt, now);
        } catch (DuplicateKeyException replay) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调 nonce 重放");
        }
    }
}
