CREATE TABLE pay_payments (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    payment_no VARCHAR(64) NOT NULL,
    order_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    amount_cents BIGINT NOT NULL,
    channel ENUM('MOCK') NOT NULL,
    status ENUM('INITIATED','SUCCEEDED','FAILED','EXPIRED') NOT NULL,
    external_txn_id VARCHAR(128) NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    succeeded_at DATETIME(3) NULL,
    failed_reason VARCHAR(500) NULL,
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_pay_payments_no (payment_no),
    UNIQUE KEY uk_pay_payments_ext (external_txn_id),
    UNIQUE KEY uk_pay_payments_idem (user_id, idempotency_key),
    KEY idx_pay_payments_order (order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE pay_refunds (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    refund_no VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    order_id BIGINT NOT NULL,
    payment_id BIGINT NOT NULL,
    amount_cents BIGINT NOT NULL,
    reason VARCHAR(500) NULL,
    status ENUM('REQUESTED','SUCCEEDED','FAILED') NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    succeeded_at DATETIME(3) NULL,
    failed_reason VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_pay_refunds_no (refund_no),
    UNIQUE KEY uk_pay_refunds_idem (user_id, idempotency_key),
    UNIQUE KEY uk_pay_refunds_payment (payment_id),
    KEY idx_pay_refunds_order (order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE pay_callbacks (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    payment_no VARCHAR(64) NOT NULL,
    external_txn_id VARCHAR(128) NOT NULL,
    payload_sha256 CHAR(64) NOT NULL,
    signature VARCHAR(256) NULL,
    received_at DATETIME(3) NOT NULL,
    applied BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE KEY uk_pay_callbacks_replay (external_txn_id, payload_sha256)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
