-- D1 / D2 (AUTH-3, SUP-2, OPS-5): ops scope tiers + four-eyes approval for large adjustments.
ALTER TABLE users
    ADD COLUMN ops_scope VARCHAR(16) NOT NULL DEFAULT 'ADMIN' AFTER role,
    ADD CONSTRAINT chk_users_ops_scope CHECK (ops_scope IN ('ADMIN', 'FINANCE', 'SUPPORT', 'AUDITOR'));

CREATE TABLE ops_approvals (
    id BIGINT NOT NULL AUTO_INCREMENT,
    kind VARCHAR(32) NOT NULL,
    requester_id BIGINT NOT NULL,
    approver_id BIGINT NULL,
    user_id BIGINT NOT NULL,
    bucket VARCHAR(16) NOT NULL,
    delta_micros BIGINT NOT NULL,
    reason VARCHAR(255) NOT NULL,
    reconciliation_item_id BIGINT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    decided_at DATETIME(3) NULL,
    expires_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_ops_approvals_status (status, id),
    KEY idx_ops_approvals_requester (requester_id, id),
    CONSTRAINT chk_ops_approvals_kind CHECK (kind IN ('WALLET_ADJUST')),
    CONSTRAINT chk_ops_approvals_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED')),
    CONSTRAINT chk_ops_approvals_bucket CHECK (bucket IN ('SUBSCRIPTION', 'PACK'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
