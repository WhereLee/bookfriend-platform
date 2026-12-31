-- BookFriend gateway schema v1 (M0).
-- Money rule: credit amounts use micros (1 CNY = 1_000_000 micros) in BIGINT columns named *_micros;
-- RMB payment amounts use fen in BIGINT columns named *_fen. Never mix the two units.
-- Ledger entries are append-only; balances in wallets/credit_grants are recomputable caches.

CREATE TABLE users (
    id BIGINT NOT NULL AUTO_INCREMENT,
    email VARCHAR(254) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role VARCHAR(16) NOT NULL DEFAULT 'READER',
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_email (email),
    CONSTRAINT chk_users_role CHECK (role IN ('READER', 'OPS')),
    CONSTRAINT chk_users_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE refresh_tokens (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    token_hash CHAR(64) NOT NULL,
    family_id CHAR(32) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    revoked_at DATETIME(3) NULL,
    replaced_by CHAR(64) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_refresh_tokens_hash (token_hash),
    KEY idx_refresh_tokens_user (user_id),
    KEY idx_refresh_tokens_family (family_id),
    CONSTRAINT fk_refresh_tokens_user FOREIGN KEY (user_id) REFERENCES users (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE device_codes (
    id BIGINT NOT NULL AUTO_INCREMENT,
    device_code_hash CHAR(64) NOT NULL,
    user_code VARCHAR(12) NOT NULL,
    client_name VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    user_id BIGINT NULL,
    interval_s INT NOT NULL DEFAULT 5,
    expires_at DATETIME(3) NOT NULL,
    consumed_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_device_codes_device_hash (device_code_hash),
    UNIQUE KEY uk_device_codes_user_code (user_code),
    KEY idx_device_codes_expiry (status, expires_at),
    CONSTRAINT chk_device_codes_status CHECK (status IN ('PENDING', 'APPROVED', 'CONSUMED', 'EXPIRED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE service_tokens (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    name VARCHAR(64) NOT NULL,
    token_prefix VARCHAR(16) NOT NULL,
    token_hash CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    last_used_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL,
    revoked_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_service_tokens_hash (token_hash),
    KEY idx_service_tokens_user (user_id),
    CONSTRAINT fk_service_tokens_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT chk_service_tokens_status CHECK (status IN ('ACTIVE', 'REVOKED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE plans (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(32) NOT NULL,
    name VARCHAR(64) NOT NULL,
    price_cents BIGINT NOT NULL,
    period_days INT NOT NULL,
    included_micros BIGINT NOT NULL,
    max_concurrency INT NOT NULL,
    rpm_limit INT NOT NULL,
    tpm_limit INT NOT NULL,
    allowed_models_json JSON NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_plans_code (code),
    CONSTRAINT chk_plans_price CHECK (price_cents >= 0),
    CONSTRAINT chk_plans_period CHECK (period_days > 0),
    CONSTRAINT chk_plans_amount CHECK (included_micros >= 0),
    CONSTRAINT chk_plans_limits CHECK (max_concurrency > 0 AND rpm_limit > 0 AND tpm_limit > 0),
    CONSTRAINT chk_plans_status CHECK (status IN ('ACTIVE', 'INACTIVE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE credit_packs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(32) NOT NULL,
    name VARCHAR(64) NOT NULL,
    price_cents BIGINT NOT NULL,
    included_micros BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_credit_packs_code (code),
    CONSTRAINT chk_credit_packs_price CHECK (price_cents >= 0),
    CONSTRAINT chk_credit_packs_amount CHECK (included_micros > 0),
    CONSTRAINT chk_credit_packs_status CHECK (status IN ('ACTIVE', 'INACTIVE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE subscriptions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    plan_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    period_start DATETIME(3) NOT NULL,
    period_end DATETIME(3) NOT NULL,
    auto_renew TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_subscriptions_user_status (user_id, status),
    KEY idx_subscriptions_due (status, period_end),
    CONSTRAINT fk_subscriptions_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT fk_subscriptions_plan FOREIGN KEY (plan_id) REFERENCES plans (id),
    CONSTRAINT chk_subscriptions_status CHECK (status IN ('ACTIVE', 'EXPIRED', 'CANCELED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE credit_grants (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    source VARCHAR(16) NOT NULL,
    bucket VARCHAR(16) NOT NULL,
    amount_micros BIGINT NOT NULL,
    remaining_micros BIGINT NOT NULL,
    period_start DATETIME(3) NULL,
    expires_at DATETIME(3) NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payment_order_id BIGINT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_credit_grants_idempotency (idempotency_key),
    KEY idx_credit_grants_user_bucket (user_id, bucket),
    CONSTRAINT chk_credit_grants_bucket CHECK (bucket IN ('SUBSCRIPTION', 'PACK')),
    CONSTRAINT chk_credit_grants_source CHECK (source IN ('SUBSCRIPTION', 'PACK', 'ADJUST')),
    CONSTRAINT chk_credit_grants_amount CHECK (
        amount_micros > 0 AND remaining_micros >= 0 AND remaining_micros <= amount_micros
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE pricing_rules (
    id BIGINT NOT NULL AUTO_INCREMENT,
    model VARCHAR(64) NOT NULL,
    input_price_micros_per_million BIGINT NOT NULL,
    output_price_micros_per_million BIGINT NOT NULL,
    effective_from DATETIME(3) NOT NULL,
    created_by BIGINT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_pricing_rules_model_effective (model, effective_from),
    KEY idx_pricing_rules_model_from (model, effective_from DESC),
    CONSTRAINT chk_pricing_rules_prices CHECK (
        input_price_micros_per_million >= 0 AND output_price_micros_per_million >= 0
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE upstream_channels (
    id BIGINT NOT NULL AUTO_INCREMENT,
    provider VARCHAR(32) NOT NULL,
    base_url VARCHAR(255) NOT NULL,
    api_key_ciphertext VARBINARY(512) NOT NULL,
    api_key_kid VARCHAR(32) NOT NULL,
    models_json JSON NOT NULL,
    weight INT NOT NULL DEFAULT 100,
    max_concurrency INT NOT NULL DEFAULT 100,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_upstream_channels_status (status),
    CONSTRAINT chk_upstream_channels_weight CHECK (weight > 0),
    CONSTRAINT chk_upstream_channels_concurrency CHECK (max_concurrency > 0),
    CONSTRAINT chk_upstream_channels_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE chat_requests (
    id BIGINT NOT NULL AUTO_INCREMENT,
    request_id CHAR(32) NOT NULL,
    user_id BIGINT NOT NULL,
    token_id BIGINT NULL,
    model VARCHAR(64) NOT NULL,
    stream TINYINT(1) NOT NULL,
    status VARCHAR(24) NOT NULL,
    settle_status VARCHAR(16) NOT NULL,
    usage_source VARCHAR(16) NULL,
    prompt_tokens INT NULL,
    completion_tokens INT NULL,
    hold_micros BIGINT NOT NULL,
    cost_micros BIGINT NULL,
    price_rule_id BIGINT NULL,
    input_unit_price BIGINT NULL,
    output_unit_price BIGINT NULL,
    ttft_ms INT NULL,
    total_ms INT NULL,
    upstream_channel_id BIGINT NULL,
    upstream_http_status INT NULL,
    error_code VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL,
    finished_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_chat_requests_request_id (request_id),
    KEY idx_chat_requests_user_created (user_id, created_at),
    KEY idx_chat_requests_status_created (status, created_at),
    KEY idx_chat_requests_settle_status (settle_status, created_at),
    CONSTRAINT chk_chat_requests_settle CHECK (settle_status IN ('HELD', 'SETTLED', 'RELEASED')),
    CONSTRAINT chk_chat_requests_usage_source CHECK (usage_source IS NULL OR usage_source IN ('UPSTREAM', 'ESTIMATED')),
    CONSTRAINT chk_chat_requests_amounts CHECK (hold_micros >= 0 AND (cost_micros IS NULL OR cost_micros >= 0))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE holds (
    id BIGINT NOT NULL AUTO_INCREMENT,
    request_id CHAR(32) NOT NULL,
    user_id BIGINT NOT NULL,
    sub_hold_micros BIGINT NOT NULL,
    pack_hold_micros BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    closed_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_holds_request_id (request_id),
    KEY idx_holds_status_expires (status, expires_at),
    KEY idx_holds_user (user_id),
    CONSTRAINT chk_holds_status CHECK (status IN ('HELD', 'SETTLED', 'RELEASED', 'EXPIRED')),
    CONSTRAINT chk_holds_amounts CHECK (sub_hold_micros >= 0 AND pack_hold_micros >= 0)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE wallets (
    user_id BIGINT NOT NULL,
    sub_balance_micros BIGINT NOT NULL DEFAULT 0,
    sub_held_micros BIGINT NOT NULL DEFAULT 0,
    pack_balance_micros BIGINT NOT NULL DEFAULT 0,
    pack_held_micros BIGINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (user_id),
    CONSTRAINT chk_wallets_sub_balance CHECK (sub_balance_micros >= 0 AND sub_held_micros >= 0),
    CONSTRAINT chk_wallets_pack_balance CHECK (pack_balance_micros >= 0 AND pack_held_micros >= 0),
    CONSTRAINT chk_wallets_sub_held CHECK (sub_held_micros <= sub_balance_micros),
    CONSTRAINT chk_wallets_pack_held CHECK (pack_held_micros <= pack_balance_micros)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE ledger_accounts (
    id BIGINT NOT NULL AUTO_INCREMENT,
    account_type VARCHAR(32) NOT NULL,
    user_id BIGINT NULL,
    user_key BIGINT GENERATED ALWAYS AS (COALESCE(user_id, 0)) STORED,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ledger_accounts_type_user (account_type, user_key),
    CONSTRAINT chk_ledger_accounts_type CHECK (
        account_type IN (
            'USER_SUBSCRIPTION', 'USER_PACK',
            'SYS_GRANT', 'SYS_CONSUMPTION', 'SYS_EXPIRE', 'SYS_ADJUSTMENT', 'SYS_REFUND'
        )
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE ledger_entries (
    id BIGINT NOT NULL AUTO_INCREMENT,
    entry_group CHAR(32) NOT NULL,
    account_id BIGINT NOT NULL,
    amount_micros BIGINT NOT NULL,
    entry_type VARCHAR(24) NOT NULL,
    request_id CHAR(32) NULL,
    grant_id BIGINT NULL,
    payment_order_id BIGINT NULL,
    refund_no VARCHAR(40) NULL,
    note VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_ledger_entries_group (entry_group),
    KEY idx_ledger_entries_account_id (account_id, id),
    CONSTRAINT fk_ledger_entries_account FOREIGN KEY (account_id) REFERENCES ledger_accounts (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE payment_orders (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_no VARCHAR(40) NOT NULL,
    user_id BIGINT NOT NULL,
    product_type VARCHAR(8) NOT NULL,
    product_code VARCHAR(32) NOT NULL,
    amount_fen BIGINT NOT NULL,
    included_micros BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL,
    channel VARCHAR(24) NOT NULL,
    channel_trade_no VARCHAR(48) NULL,
    pay_url VARCHAR(512) NULL,
    expire_at DATETIME(3) NOT NULL,
    paid_at DATETIME(3) NULL,
    closed_at DATETIME(3) NULL,
    idempotency_key VARCHAR(128) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_payment_orders_order_no (order_no),
    UNIQUE KEY uk_payment_orders_channel_trade (channel, channel_trade_no),
    KEY idx_payment_orders_status_expire (status, expire_at),
    KEY idx_payment_orders_user_created (user_id, created_at),
    CONSTRAINT chk_payment_orders_type CHECK (product_type IN ('PLAN', 'PACK')),
    CONSTRAINT chk_payment_orders_amount CHECK (amount_fen > 0 AND included_micros > 0),
    CONSTRAINT chk_payment_orders_status CHECK (
        status IN ('CREATED', 'PAYING', 'PAID', 'CLOSED', 'PARTIAL_REFUNDED', 'REFUNDED')
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE refund_orders (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_no VARCHAR(40) NOT NULL,
    order_no VARCHAR(40) NOT NULL,
    user_id BIGINT NOT NULL,
    amount_fen BIGINT NOT NULL,
    reason VARCHAR(255) NOT NULL,
    status VARCHAR(16) NOT NULL,
    channel_refund_no VARCHAR(48) NULL,
    fail_reason VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL,
    finished_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_orders_refund_no (refund_no),
    KEY idx_refund_orders_order_status (order_no, status),
    KEY idx_refund_orders_user_created (user_id, created_at),
    CONSTRAINT chk_refund_orders_amount CHECK (amount_fen > 0),
    CONSTRAINT chk_refund_orders_status CHECK (status IN ('APPLYING', 'SUCCESS', 'FAILED', 'REJECTED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE payment_callbacks (
    id BIGINT NOT NULL AUTO_INCREMENT,
    channel VARCHAR(24) NOT NULL,
    event_type VARCHAR(24) NOT NULL,
    notify_id VARCHAR(64) NOT NULL,
    channel_trade_no VARCHAR(64) NOT NULL,
    signature_valid TINYINT(1) NOT NULL DEFAULT 0,
    payload_hash CHAR(64) NOT NULL,
    payload_json JSON NULL,
    result VARCHAR(24) NOT NULL,
    processed_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_payment_callbacks_notify (channel, notify_id),
    KEY idx_payment_callbacks_trade (channel, event_type, channel_trade_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE reconciliation_runs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    kind VARCHAR(16) NOT NULL,
    biz_date DATE NOT NULL,
    status VARCHAR(16) NOT NULL,
    started_at DATETIME(3) NOT NULL,
    finished_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_reconciliation_runs_kind_date (kind, biz_date),
    CONSTRAINT chk_reconciliation_runs_kind CHECK (kind IN ('USAGE', 'PAYMENT', 'LEDGER'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE reconciliation_items (
    id BIGINT NOT NULL AUTO_INCREMENT,
    run_id BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    request_id CHAR(32) NULL,
    order_no VARCHAR(40) NULL,
    channel_id BIGINT NULL,
    local_micros BIGINT NOT NULL DEFAULT 0,
    external_micros BIGINT NOT NULL DEFAULT 0,
    diff_micros BIGINT NOT NULL DEFAULT 0,
    type VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    resolved_by BIGINT NULL,
    note VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL,
    resolved_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    KEY idx_reconciliation_items_run_status (run_id, status),
    CONSTRAINT fk_reconciliation_items_run FOREIGN KEY (run_id) REFERENCES reconciliation_runs (id),
    CONSTRAINT chk_reconciliation_items_status CHECK (status IN ('OPEN', 'RESOLVED', 'IGNORED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE outbox_events (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_type VARCHAR(48) NOT NULL,
    aggregate_type VARCHAR(32) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    payload_json JSON NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(3) NOT NULL,
    last_error VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL,
    published_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    KEY idx_outbox_events_status_next (status, next_attempt_at),
    CONSTRAINT chk_outbox_events_status CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE notifications (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    kind VARCHAR(24) NOT NULL,
    title VARCHAR(128) NOT NULL,
    body VARCHAR(1000) NOT NULL,
    dedupe_key VARCHAR(128) NOT NULL,
    read_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_notifications_dedupe (dedupe_key),
    KEY idx_notifications_user_created (user_id, created_at),
    CONSTRAINT chk_notifications_kind CHECK (kind IN ('LOW_BALANCE', 'PAYMENT_OK', 'GRANT', 'RECON_DIFF'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE audit_logs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    actor_type VARCHAR(16) NOT NULL,
    actor_id VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    target_type VARCHAR(32) NOT NULL,
    target_id VARCHAR(64) NOT NULL,
    before_json JSON NULL,
    after_json JSON NULL,
    trace_id VARCHAR(64) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_audit_logs_target (target_type, target_id),
    KEY idx_audit_logs_actor_created (actor_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE idempotency_keys (
    user_id BIGINT NOT NULL,
    scope VARCHAR(64) NOT NULL,
    key_hash CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    response_status INT NULL,
    response_json JSON NULL,
    expires_at DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (user_id, scope, key_hash),
    KEY idx_idempotency_keys_expiry (expires_at),
    CONSTRAINT chk_idempotency_keys_status CHECK (status IN ('IN_PROGRESS', 'COMPLETED', 'FAILED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- System ledger counterpart accounts (user_id NULL => user_key 0).
INSERT INTO ledger_accounts (account_type, user_id, created_at)
VALUES
    ('SYS_GRANT', NULL, NOW(3)),
    ('SYS_CONSUMPTION', NULL, NOW(3)),
    ('SYS_EXPIRE', NULL, NOW(3)),
    ('SYS_ADJUSTMENT', NULL, NOW(3)),
    ('SYS_REFUND', NULL, NOW(3));
