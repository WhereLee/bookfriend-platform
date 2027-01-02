package com.bookfriend.gateway.wallet.aop;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Innermost aspect (order 400, inside the transaction): requires an active transaction, verifies
 * bucket invariants after a successful mutation and records latency; violations throw loudly
 * instead of allowing silent balance corruption.
 */
@Aspect
@Component
@Order(400)
public class WalletMutationAspect {

    private static final Logger log = LoggerFactory.getLogger(WalletMutationAspect.class);

    private final WalletMapper walletMapper;
    private final GatewayMetrics metrics;

    public WalletMutationAspect(WalletMapper walletMapper, GatewayMetrics metrics) {
        this.walletMapper = walletMapper;
        this.metrics = metrics;
    }

    @Around("@annotation(com.bookfriend.gateway.wallet.aop.WalletMutation)")
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("@WalletMutation requires an active transaction: "
                    + joinPoint.getSignature().toShortString());
        }
        Long userId = firstUserId(joinPoint.getArgs());
        long started = System.nanoTime();
        Object result = joinPoint.proceed();
        if (userId != null) {
            assertInvariants(userId, joinPoint.getSignature().toShortString());
        }
        metrics.walletMutation(joinPoint.getSignature().getName(), System.nanoTime() - started);
        return result;
    }

    private void assertInvariants(long userId, String method) {
        WalletRow wallet = walletMapper.selectByUserId(userId);
        if (wallet == null) {
            throw new IllegalStateException("wallet missing after mutation: " + method + " user=" + userId);
        }
        long subBalance = wallet.getSubBalanceMicros().amount();
        long subHeld = wallet.getSubHeldMicros().amount();
        long packBalance = wallet.getPackBalanceMicros().amount();
        long packHeld = wallet.getPackHeldMicros().amount();
        if (subBalance < 0
                || subHeld < 0
                || packBalance < 0
                || packHeld < 0
                || subHeld > subBalance
                || packHeld > packBalance) {
            log.error("wallet invariant violation after mutation: method={} userId={}", method, userId);
            throw new com.bookfriend.gateway.wallet.service.SettleInvariantViolationException(
                    "wallet-mutation:" + method, userId, "wallet invariant violated after " + method);
        }
    }

    private static Long firstUserId(Object[] args) {
        if (args != null && args.length > 0 && args[0] instanceof Number number) {
            return number.longValue();
        }
        return null;
    }
}
