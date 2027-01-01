package com.bookfriend.gateway.aop;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.common.trace.TraceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import net.logstash.logback.argument.StructuredArguments;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.annotation.Order;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Outermost aspect (order 100): records who did what to which target and whether it succeeded,
 * including failures thrown by inner aspects ({@code @Idempotent}/{@code @Transactional}).
 * Audit write failure is retried once, then logged + metered (never masks the business result).
 */
@Aspect
@Component
@Order(100)
public class AuditLogAspect {

    private static final Logger log = LoggerFactory.getLogger(AuditLogAspect.class);

    private final AuditWriter auditWriter;
    private final ObjectMapper objectMapper;
    private final GatewayMetrics metrics;
    private final ExpressionParser parser = new SpelExpressionParser();
    private final DefaultParameterNameDiscoverer parameterNames = new DefaultParameterNameDiscoverer();

    public AuditLogAspect(AuditWriter auditWriter, ObjectMapper objectMapper, GatewayMetrics metrics) {
        this.auditWriter = auditWriter;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    @Around("@annotation(auditLog)")
    public Object around(ProceedingJoinPoint joinPoint, AuditLog auditLog) throws Throwable {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        MethodBasedEvaluationContext context =
                new MethodBasedEvaluationContext(joinPoint.getTarget(), method, joinPoint.getArgs(), parameterNames);
        String targetId = resolveTargetId(context, auditLog, null);
        String beforeJson = evaluateBefore(context, auditLog.before());
        Actor actor = currentActor();
        String traceId = TraceContext.currentTraceId();
        try {
            Object result = joinPoint.proceed();
            String resolvedTargetId = resolveTargetId(context, auditLog, result);
            writeAudit(actor, auditLog, resolvedTargetId, beforeJson, successJson(), traceId);
            return result;
        } catch (Throwable failure) {
            writeAudit(actor, auditLog, targetId, beforeJson, failureJson(failure), traceId);
            throw failure;
        }
    }

    private void writeAudit(
            Actor actor, AuditLog auditLog, String targetId, String beforeJson, String afterJson, String traceId) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                auditWriter.write(
                        actor.type(),
                        actor.id(),
                        auditLog.action(),
                        auditLog.targetType(),
                        targetId,
                        beforeJson,
                        afterJson,
                        traceId == null ? "" : traceId);
                return;
            } catch (RuntimeException e) {
                if (attempt == 0) {
                    continue;
                }
                metrics.auditWriteFailure(auditLog.action());
                log.error(
                        "audit log write failed",
                        StructuredArguments.kv("event", "audit_write_failed"),
                        StructuredArguments.kv("outcome", "failed"),
                        StructuredArguments.kv("action", auditLog.action()),
                        StructuredArguments.kv("targetId", targetId),
                        e);
            }
        }
    }

    private String resolveTargetId(MethodBasedEvaluationContext context, AuditLog auditLog, Object result) {
        try {
            context.setVariable("result", result);
            Object value = parser.parseExpression(auditLog.targetId()).getValue(context);
            return value == null ? "unknown" : String.valueOf(value);
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    private String evaluateBefore(MethodBasedEvaluationContext context, String expression) {
        if (expression == null || expression.isBlank()) {
            return null;
        }
        try {
            Object value = parser.parseExpression(expression).getValue(context);
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("value", value);
            com.fasterxml.jackson.databind.JsonNode tree = objectMapper.valueToTree(snapshot);
            maskSensitive(tree);
            return objectMapper.writeValueAsString(tree);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    /** Masks credential-like fields before audit snapshots are persisted (never store key material). */
    private static void maskSensitive(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            com.fasterxml.jackson.databind.node.ObjectNode object =
                    (com.fasterxml.jackson.databind.node.ObjectNode) node;
            java.util.Iterator<String> names = object.fieldNames();
            java.util.List<String> fields = new java.util.ArrayList<>();
            names.forEachRemaining(fields::add);
            for (String field : fields) {
                if (isSensitiveField(field)) {
                    object.put(field, "***");
                } else {
                    maskSensitive(object.get(field));
                }
            }
        } else if (node.isArray()) {
            for (com.fasterxml.jackson.databind.JsonNode child : node) {
                maskSensitive(child);
            }
        }
    }

    private static boolean isSensitiveField(String field) {
        String lower = field.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("password")
                || lower.contains("secret")
                || lower.contains("apikey")
                || lower.contains("privatekey")
                || lower.contains("credential")
                || lower.equals("authorization")
                || lower.endsWith("token");
    }

    private String successJson() {
        return "{\"result\":\"SUCCESS\"}";
    }

    private String failureJson(Throwable failure) {
        String errorCode = failure instanceof ApiException api
                ? api.errorCode().code()
                : failure.getClass().getSimpleName();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("result", "FAILED");
            body.put("errorCode", errorCode);
            return objectMapper.writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "{\"result\":\"FAILED\",\"errorCode\":\"UNKNOWN\"}";
        }
    }

    private static Actor currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return new Actor("USER", Long.toString(principal.userId()));
        }
        if (authentication != null
                && authentication.isAuthenticated()
                && !"anonymousUser".equals(authentication.getName())) {
            return new Actor("SYSTEM", authentication.getName());
        }
        return new Actor("SYSTEM", "system");
    }

    private record Actor(String type, String id) {}
}
