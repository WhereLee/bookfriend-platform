ALTER TABLE pay_payments
    ADD COLUMN channel_payment_no VARCHAR(64) NULL AFTER external_txn_id,
    ADD COLUMN channel_pay_url VARCHAR(512) NULL AFTER channel_payment_no,
    ADD COLUMN channel_expire_at DATETIME(3) NULL AFTER channel_pay_url,
    ADD COLUMN channel_status VARCHAR(24) NULL AFTER channel_expire_at,
    ADD COLUMN last_channel_sync_at DATETIME(3) NULL AFTER channel_status,
    ADD UNIQUE KEY uk_pay_payments_channel_no (channel_payment_no);

ALTER TABLE pay_refunds
    MODIFY COLUMN status ENUM('REQUESTED','PROCESSING','SUCCEEDED','FAILED','UNKNOWN') NOT NULL,
    ADD COLUMN channel_refund_no VARCHAR(64) NULL AFTER succeeded_at,
    ADD COLUMN channel_status VARCHAR(24) NULL AFTER channel_refund_no,
    ADD COLUMN attempt_count INT NOT NULL DEFAULT 0 AFTER channel_status,
    ADD COLUMN next_query_at DATETIME(3) NULL AFTER attempt_count,
    ADD COLUMN locked_until DATETIME(3) NULL AFTER next_query_at,
    ADD COLUMN lease_owner VARCHAR(128) NULL AFTER locked_until,
    ADD COLUMN last_error VARCHAR(1000) NULL AFTER lease_owner,
    ADD COLUMN channel_requested_at DATETIME(3) NULL AFTER last_error,
    ADD COLUMN channel_completed_at DATETIME(3) NULL AFTER channel_requested_at,
    ADD UNIQUE KEY uk_pay_refunds_channel_no (channel_refund_no);

CREATE TABLE pay_refund_attempts (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    refund_no VARCHAR(64) NOT NULL,
    attempt_no INT NOT NULL,
    request_no VARCHAR(64) NOT NULL,
    operation VARCHAR(16) NOT NULL,
    result VARCHAR(16) NOT NULL,
    error_message VARCHAR(500) NULL,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    response_summary VARCHAR(1000) NULL,
    created_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_pay_refund_attempts (refund_no, attempt_no),
    UNIQUE KEY uk_pay_refund_attempts_request (request_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
