CREATE TABLE common_internal_nonces (
    nonce VARCHAR(64) PRIMARY KEY,
    expires_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    KEY idx_common_internal_nonces_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE qt_reservations
    ADD COLUMN lease_started_at DATETIME(3) NULL AFTER pricing_rule_id,
    ADD COLUMN max_lease_at DATETIME(3) NULL AFTER lease_started_at,
    ADD COLUMN renew_count INT NOT NULL DEFAULT 0 AFTER max_lease_at,
    ADD KEY idx_qt_reservations_user_status (user_id, status);

UPDATE qt_reservations
SET lease_started_at = created_at,
    max_lease_at = DATE_ADD(created_at, INTERVAL 240 MINUTE)
WHERE lease_started_at IS NULL OR max_lease_at IS NULL;

ALTER TABLE qt_reservations
    MODIFY COLUMN lease_started_at DATETIME(3) NOT NULL,
    MODIFY COLUMN max_lease_at DATETIME(3) NOT NULL;
