package com.bookfriend.gateway.aop;

import com.bookfriend.gateway.aop.mapper.IdempotencyMapper;
import com.bookfriend.gateway.aop.model.IdempotencyRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reserves {@code (userId, scope, key)} in {@code idempotency_keys} before the business method runs
 * (own REQUIRES_NEW transaction), replays the stored response for completed keys, answers 409
 * {@code IDEMPOTENCY_IN_PROGRESS} for concurrent duplicates and releases failed attempts for retry.
 */
@Aspect
@Component
@Order(200)
public class IdempotentAspect {

    private static final String STATUS_IN_PROGRESS = "IN_PROGRESS";
    private static final String STATUS_COMPLETED = "COMPLETED";
    private static final String STATUS_FAILED = "FAILED";
    private static final int REPLAY_STATUS_OK = 200;

    private final IdempotencyMapper idempotencyMapper;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate requiresNew;
    private final ExpressionParser parser = new SpelExpressionParser();
    private final DefaultParameterNameDiscoverer parameterNames = new DefaultParameterNameDiscoverer();

    public IdempotentAspect(
            IdempotencyMapper idempotencyMapper,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.idempotencyMapper = idempotencyMapper;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Around("@annotation(idempotent)")
    public Object around(ProceedingJoinPoint joinPoint, Idempotent idempotent) throws Throwable {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        // Method-based evaluation resolves parameter names (#userId, #idempotencyKey, ...) reliably.
        org.springframework.expression.EvaluationContext evaluationContext =
                new org.springframework.context.expression.MethodBasedEvaluationContext(
                        joinPoint.getTarget(), method, joinPoint.getArgs(), parameterNames);
        Long userId = parser.parseExpression(idempotent.userId()).getValue(evaluationContext, Long.class);
        String key = parser.parseExpression(idempotent.key()).getValue(evaluationContext, String.class);
        if (userId == null || key == null || key.isBlank()) {
            throw new IllegalArgumentException("idempotency key must be provided for " + method.getName());
        }
        String scope = idempotent.scope();
        String keyHash = Tokens.sha256Hex(key);
        String requestHash = fingerprint(joinPoint.getArgs());
        Instant now = clock.instant();
        Instant expiresAt = now.plusSeconds(idempotent.ttlSeconds());

        Reservation reservation =
                requiresNew.execute(status -> reserveOrLoad(userId, scope, keyHash, requestHash, expiresAt, now));
        if (reservation.replay()) {
            IdempotentContext.markReplayed();
            return replay(reservation.responseJson(), signature.getReturnType());
        }
        try {
            Object result = joinPoint.proceed();
            String json = objectMapper.writeValueAsString(result);
            requiresNew.executeWithoutResult(status ->
                    idempotencyMapper.markCompleted(userId, scope, keyHash, REPLAY_STATUS_OK, json, clock.instant()));
            return result;
        } catch (Throwable failure) {
            requiresNew.executeWithoutResult(
                    status -> idempotencyMapper.markFailed(userId, scope, keyHash, clock.instant()));
            throw failure;
        }
    }

    private Reservation reserveOrLoad(
            long userId, String scope, String keyHash, String requestHash, Instant expiresAt, Instant now) {
        try {
            idempotencyMapper.insertReserve(userId, scope, keyHash, requestHash, STATUS_IN_PROGRESS, expiresAt, now);
            return new Reservation(false, null);
        } catch (DuplicateKeyException duplicate) {
            IdempotencyRow existing = idempotencyMapper.select(userId, scope, keyHash);
            if (existing == null) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_IN_PROGRESS).withRetryAfter(1);
            }
            if (STATUS_COMPLETED.equals(existing.getStatus())) {
                // OPS-4: the key is bound to the request payload; a different payload under the
                // same key is rejected instead of returning the earlier response.
                if (requestHash != null
                        && existing.getRequestHash() != null
                        && !requestHash.equals(existing.getRequestHash())) {
                    throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
                }
                return new Reservation(true, existing.getResponseJson());
            }
            if (STATUS_FAILED.equals(existing.getStatus())
                    && idempotencyMapper.reacquireFailed(userId, scope, keyHash, requestHash, expiresAt, now) == 1) {
                return new Reservation(false, null);
            }
            throw new ApiException(ErrorCode.IDEMPOTENCY_IN_PROGRESS).withRetryAfter(1);
        }
    }

    /** Stable fingerprint of the method arguments (null when an argument cannot be serialized). */
    private String fingerprint(Object[] args) {
        try {
            return Tokens.sha256Hex(objectMapper.writeValueAsString(args));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    private Object replay(String responseJson, Class<?> returnType) throws Exception {
        if (responseJson == null) {
            return null;
        }
        return objectMapper.readValue(responseJson, returnType);
    }

    private record Reservation(boolean replay, String responseJson) {}
}
