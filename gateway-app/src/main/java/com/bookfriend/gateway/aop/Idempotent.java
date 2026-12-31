package com.bookfriend.gateway.aop;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an application-service use case as idempotent per {@code (userId, scope, key)}. Applied on
 * the implementation method; the aspect runs outside the business transaction (order 200).
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Idempotent {

    /** Logical use-case name stored in {@code idempotency_keys.scope}. */
    String scope();

    /** SpEL expression over method parameters producing the caller-supplied idempotency key. */
    String key();

    /** SpEL expression resolving the owning user id (defaults to {@code #userId}). */
    String userId() default "#userId";

    /** How long the key is remembered before it may be purged, in seconds. */
    int ttlSeconds() default 86_400;
}
