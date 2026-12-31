-- Self-service password reset through the mock outbound channel (email/SMS sandbox), plus
-- device-code polling pacing (RFC 8628 slow_down support).
CREATE TABLE outbound_messages (
    id BIGINT NOT NULL AUTO_INCREMENT,
    channel VARCHAR(8) NOT NULL,
    recipient VARCHAR(255) NOT NULL,
    template VARCHAR(32) NOT NULL,
    subject VARCHAR(128) NULL,
    body VARCHAR(1000) NOT NULL,
    code VARCHAR(12) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_outbound_messages_created (created_at),
    CONSTRAINT chk_outbound_messages_channel CHECK (channel IN ('EMAIL', 'SMS'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE password_reset_codes (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    code_hash CHAR(64) NOT NULL,
    channel VARCHAR(8) NOT NULL,
    recipient VARCHAR(255) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    expires_at DATETIME(3) NOT NULL,
    consumed_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_password_reset_codes_user (user_id, id),
    CONSTRAINT chk_password_reset_codes_channel CHECK (channel IN ('EMAIL', 'SMS'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE device_codes
    ADD COLUMN last_polled_at DATETIME(3) NULL AFTER interval_s;
