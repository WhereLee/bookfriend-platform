CREATE TABLE qt_pricing_rules (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    provider VARCHAR(64) NOT NULL,
    model VARCHAR(64) NOT NULL,
    input_credits_per_k BIGINT NOT NULL,
    output_credits_per_k BIGINT NOT NULL,
    reasoning_credits_per_k BIGINT NOT NULL,
    cached_credits_per_k BIGINT NOT NULL,
    effective_from DATETIME(3) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO qt_pricing_rules
    (provider, model, input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
     cached_credits_per_k, effective_from, active, created_at)
VALUES
    ('default', 'default', 1, 2, 2, 0, '2026-01-01 00:00:00', TRUE, '2026-01-01 00:00:00');

CREATE TABLE qt_reservations (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    reservation_no VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    client_message_id VARCHAR(128) NOT NULL,
    job_type VARCHAR(32) NOT NULL,
    reserved_credits BIGINT NOT NULL,
    actual_credits BIGINT NOT NULL DEFAULT 0,
    unbilled_credits BIGINT NOT NULL DEFAULT 0,
    status ENUM('RESERVED','SETTLED','RELEASED','EXPIRED') NOT NULL,
    usage_json VARCHAR(4000) NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    settled_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_qt_reservations_no (reservation_no),
    UNIQUE KEY uk_qt_reservations_idem (idempotency_key),
    KEY idx_qt_reservations_expiry (status, expires_at),
    KEY idx_qt_reservations_user (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE qt_usages (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    reservation_no VARCHAR(64) NOT NULL,
    outcome ENUM('SUCCESS','CANCELLED','ERROR') NOT NULL,
    prompt_tokens BIGINT NOT NULL DEFAULT 0,
    completion_tokens BIGINT NOT NULL DEFAULT 0,
    reasoning_tokens BIGINT NOT NULL DEFAULT 0,
    cached_tokens BIGINT NOT NULL DEFAULT 0,
    cache_miss_tokens BIGINT NOT NULL DEFAULT 0,
    llm_calls INT NOT NULL DEFAULT 0,
    tool_calls INT NOT NULL DEFAULT 0,
    web_calls INT NOT NULL DEFAULT 0,
    job_type VARCHAR(32) NOT NULL,
    reported_at DATETIME(3) NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_qt_usages_idem (idempotency_key),
    KEY idx_qt_usages_reservation (reservation_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
