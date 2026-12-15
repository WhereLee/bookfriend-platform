CREATE TABLE pay_callback_nonces (
    nonce VARCHAR(64) PRIMARY KEY,
    expires_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    KEY idx_pay_callback_nonces_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE pay_callbacks
    ADD COLUMN raw_payload MEDIUMBLOB NULL AFTER payload_sha256,
    ADD COLUMN verified BOOLEAN NOT NULL DEFAULT FALSE AFTER signature,
    ADD COLUMN signature_timestamp BIGINT NULL AFTER verified,
    ADD COLUMN signature_nonce VARCHAR(64) NULL AFTER signature_timestamp,
    ADD COLUMN status ENUM('RECEIVED','PROCESSING','PROCESSED','RETRY','DEAD') NOT NULL DEFAULT 'RECEIVED' AFTER applied,
    ADD COLUMN attempt_count INT NOT NULL DEFAULT 0 AFTER status,
    ADD COLUMN next_attempt_at DATETIME(3) NULL AFTER attempt_count,
    ADD COLUMN locked_until DATETIME(3) NULL AFTER next_attempt_at,
    ADD COLUMN lease_owner VARCHAR(128) NULL AFTER locked_until,
    ADD COLUMN last_error VARCHAR(1000) NULL AFTER lease_owner,
    ADD COLUMN processed_at DATETIME(3) NULL AFTER last_error;

UPDATE pay_callbacks
SET status = CASE WHEN applied = TRUE THEN 'PROCESSED' ELSE 'DEAD' END,
    processed_at = CASE WHEN applied = TRUE THEN COALESCE(updated_at, received_at) ELSE NULL END,
    last_error = CASE WHEN applied = FALSE THEN 'LEGACY_UNVERIFIED_CALLBACK' ELSE NULL END,
    next_attempt_at = NULL,
    verified = FALSE;

ALTER TABLE pay_callbacks
    ADD KEY idx_pay_callbacks_inbox (status, next_attempt_at),
    ADD KEY idx_pay_callbacks_lease (status, locked_until);

CREATE TABLE mockpay_recon_reports (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    run_at DATETIME(3) NOT NULL,
    scope VARCHAR(32) NOT NULL,
    diff_json MEDIUMTEXT NOT NULL,
    status ENUM('OK','MISMATCH') NOT NULL,
    created_at DATETIME(3) NOT NULL,
    KEY idx_mockpay_recon_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
