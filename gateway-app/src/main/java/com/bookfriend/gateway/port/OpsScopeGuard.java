package com.bookfriend.gateway.port;

/**
 * D1 (AUTH-3 / SUP-2 / OPS-5): resolves the fine-grained scope of the authenticated OPS caller
 * ({@code ADMIN} / {@code FINANCE} / {@code SUPPORT} / {@code AUDITOR}) so every domain can enforce
 * least-privilege without touching auth persistence. Implemented by auth; usable from SpEL as
 * {@code @opsScope}.
 */
public interface OpsScopeGuard {

    /** True when the current OPS caller's scope is one of the given scopes. */
    boolean hasAny(String... scopes);

    /** Like {@link #hasAny} but throws 403 when the scope does not match. */
    void requireAny(String... scopes);

    /** Current OPS scope, or {@code null} when the caller is not an active OPS principal. */
    String currentScope();
}
