package com.bookfriend.gateway.aop;

import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes audit rows either in an independent REQUIRES_NEW transaction (survives business
 * rollbacks) or inside the caller's transaction for money mutations (audit commits or rolls back
 * atomically with the ledger).
 */
@Component
public class AuditWriter {

    private final AuditMapper auditMapper;
    private final Clock clock;
    private final TransactionTemplate requiresNew;

    public AuditWriter(AuditMapper auditMapper, Clock clock, PlatformTransactionManager transactionManager) {
        this.auditMapper = auditMapper;
        this.clock = clock;
        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void write(
            String actorType,
            String actorId,
            String action,
            String targetType,
            String targetId,
            String beforeJson,
            String afterJson,
            String traceId) {
        Instant now = clock.instant();
        requiresNew.executeWithoutResult(status -> auditMapper.insert(
                actorType, actorId, action, targetType, targetId, beforeJson, afterJson, traceId, now));
    }

    /** Writes an audit row inside the caller's active transaction (same commit/rollback as the business write). */
    public void writeInTx(
            String actorType,
            String actorId,
            String action,
            String targetType,
            String targetId,
            String beforeJson,
            String afterJson,
            String traceId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("audit writeInTx requires an active transaction");
        }
        auditMapper.insert(
                actorType,
                actorId,
                action,
                targetType,
                targetId,
                beforeJson,
                afterJson,
                traceId == null ? "" : traceId,
                clock.instant());
    }
}
