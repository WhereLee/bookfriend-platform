package com.bookfriend.gateway.aop;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a write use case whose actor/action/target/outcome must be persisted to {@code audit_logs}
 * for both success and failure (outermost aspect, order 100; audit written in REQUIRES_NEW).
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AuditLog {

    /** Logical action name, e.g. {@code REFUND_APPLY}. */
    String action();

    /** Target entity type, e.g. {@code PAYMENT_ORDER}. */
    String targetType();

    /** SpEL expression resolving the target id from method arguments ({@code #p0}, names, ...). */
    String targetId() default "#p0";

    /** Optional SpEL expression captured before the method runs (stored as JSON value). */
    String before() default "";
}
