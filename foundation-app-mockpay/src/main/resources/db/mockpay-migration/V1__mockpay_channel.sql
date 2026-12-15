CREATE TABLE mp_payment_orders (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    channel_payment_no VARCHAR(64) NOT NULL,
    merchant_payment_no VARCHAR(64) NOT NULL,
    amount_cents BIGINT NOT NULL,
    subject VARCHAR(256) NULL,
    status ENUM('INITIATED','PAID','FAILED','EXPIRED') NOT NULL,
    pay_url VARCHAR(512) NOT NULL,
    expire_at DATETIME(3) NOT NULL,
    notify_url VARCHAR(512) NOT NULL,
    external_txn_id VARCHAR(128) NULL,
    paid_at DATETIME(3) NULL,
    fail_reason VARCHAR(500) NULL,
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_mp_payment_channel_no (channel_payment_no),
    UNIQUE KEY uk_mp_payment_merchant_no (merchant_payment_no),
    KEY idx_mp_payment_status_expire (status, expire_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE mp_refund_orders (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    channel_refund_no VARCHAR(64) NOT NULL,
    merchant_refund_no VARCHAR(64) NOT NULL,
    channel_payment_no VARCHAR(64) NOT NULL,
    amount_cents BIGINT NOT NULL,
    reason VARCHAR(500) NULL,
    status ENUM('PROCESSING','SUCCEEDED','FAILED') NOT NULL,
    fail_reason VARCHAR(500) NULL,
    auto_complete_at DATETIME(3) NULL,
    completed_at DATETIME(3) NULL,
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_mp_refund_channel_no (channel_refund_no),
    UNIQUE KEY uk_mp_refund_merchant_no (merchant_refund_no),
    KEY idx_mp_refund_payment (channel_payment_no),
    KEY idx_mp_refund_auto (status, auto_complete_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE mp_callback_deliveries (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    event_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    merchant_payment_no VARCHAR(64) NOT NULL,
    external_txn_id VARCHAR(128) NOT NULL,
    target_url VARCHAR(512) NOT NULL,
    payload_json MEDIUMTEXT NOT NULL,
    payload_sha256 CHAR(64) NOT NULL,
    signature VARCHAR(128) NULL,
    status ENUM('NEW','PROCESSING','DELIVERED','DEAD') NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 6,
    next_attempt_at DATETIME(3) NOT NULL,
    locked_until DATETIME(3) NULL,
    lease_owner VARCHAR(128) NULL,
    last_error VARCHAR(1000) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    delivered_at DATETIME(3) NULL,
    KEY idx_mp_callback_due (status, next_attempt_at),
    KEY idx_mp_callback_event (event_id),
    KEY idx_mp_callback_txn (external_txn_id),
    KEY idx_mp_callback_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE mp_request_nonces (
    nonce VARCHAR(64) PRIMARY KEY,
    expires_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    KEY idx_mp_request_nonces_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
