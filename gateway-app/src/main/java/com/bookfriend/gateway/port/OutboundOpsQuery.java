package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/**
 * Read-only ops inbox of the mock outbound channel (notify implements). Raw recipients/bodies are
 * returned for masking at the ops edge; verification codes are never part of the view.
 */
public interface OutboundOpsQuery {

    /** Most recent outbound messages (newest first); out-of-range limits are rejected with 400. */
    List<OutboundMessage> recent(Integer limit);

    record OutboundMessage(
            Long id,
            String channel,
            String recipient,
            String template,
            String subject,
            String body,
            Instant createdAt) {}
}
