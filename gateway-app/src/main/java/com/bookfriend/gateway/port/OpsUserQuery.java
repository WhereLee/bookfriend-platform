package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/**
 * Read-only ops lookup of user accounts (auth implements). Only identity columns needed by the ops
 * console are exposed; credentials and session state never cross this port.
 */
public interface OpsUserQuery {

    long countAll();

    /** Accounts that are not {@code ACTIVE} (disabled / suspended). */
    long countDisabled();

    /** Keyset page (newest id first); {@code query} filters by email substring or exact id. */
    Page page(String query, Long beforeId, int limit);

    record UserSummary(long id, String email, String role, String status, Instant createdAt) {}

    record Page(List<UserSummary> items, Long nextBeforeId) {}
}
