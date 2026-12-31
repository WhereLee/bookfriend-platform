-- P2-4: reader dispute tickets closed loop. A ticket is a small thread between one reader and
-- the ops desk, optionally pinned to the requestId / orderNo the reader is disputing. Ops actions
-- (claim / reply / resolve / close) are audited; every state change notifies the reader.
CREATE TABLE support_tickets (
    id BIGINT NOT NULL AUTO_INCREMENT,
    ticket_no VARCHAR(32) NOT NULL,
    user_id BIGINT NOT NULL,
    category VARCHAR(16) NOT NULL,
    subject VARCHAR(120) NOT NULL,
    request_id VARCHAR(64) NULL,
    order_no VARCHAR(32) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    resolution VARCHAR(16) NULL,
    resolution_note VARCHAR(500) NULL,
    assigned_ops_id BIGINT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    resolved_at DATETIME(3) NULL,
    closed_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_support_tickets_no (ticket_no),
    KEY idx_support_tickets_user (user_id, id),
    KEY idx_support_tickets_status (status, id),
    CONSTRAINT chk_support_tickets_status CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED')),
    CONSTRAINT chk_support_tickets_category CHECK (category IN ('BILLING', 'USAGE', 'ACCOUNT', 'OTHER')),
    CONSTRAINT chk_support_tickets_resolution CHECK (
        resolution IS NULL OR resolution IN ('EXPLAINED', 'REFUNDED', 'ADJUSTED', 'NO_ACTION')
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE support_ticket_messages (
    id BIGINT NOT NULL AUTO_INCREMENT,
    ticket_id BIGINT NOT NULL,
    author_role VARCHAR(8) NOT NULL,
    author_id BIGINT NOT NULL,
    body VARCHAR(2000) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_support_ticket_messages_ticket (ticket_id, id),
    CONSTRAINT chk_support_ticket_messages_role CHECK (author_role IN ('READER', 'OPS'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE notifications DROP CHECK chk_notifications_kind;
ALTER TABLE notifications ADD CONSTRAINT chk_notifications_kind CHECK (
    kind IN ('LOW_BALANCE', 'PAYMENT_OK', 'GRANT', 'RECON_DIFF', 'QUOTA_WARN', 'RENEWAL_UPCOMING',
             'RENEWAL_FAILED', 'SUBSCRIPTION_EXPIRED', 'REFUND_OK', 'RENEWAL_AFTER_CANCEL',
             'TICKET_REPLY', 'TICKET_RESOLVED')
);
