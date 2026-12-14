CREATE TABLE wlt_accounts (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    available_credits BIGINT NOT NULL DEFAULT 0,
    frozen_credits BIGINT NOT NULL DEFAULT 0,
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_wlt_accounts_user (user_id),
    CONSTRAINT ck_wlt_accounts_available CHECK (available_credits >= 0),
    CONSTRAINT ck_wlt_accounts_frozen CHECK (frozen_credits >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wlt_credit_lots (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    source_order_id BIGINT NOT NULL,
    granted_credits BIGINT NOT NULL,
    consumed_credits BIGINT NOT NULL DEFAULT 0,
    status ENUM('ACTIVE','DEPLETED','REFUNDED') NOT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_wlt_lots_order (source_order_id),
    KEY idx_wlt_lots_user (user_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wlt_pay_txns (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    txn_no VARCHAR(64) NOT NULL,
    type VARCHAR(32) NOT NULL,
    ref_type VARCHAR(32) NOT NULL,
    ref_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_wlt_pay_txns_no (txn_no),
    UNIQUE KEY uk_wlt_pay_txns_idem (idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wlt_pay_entries (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    txn_id BIGINT NOT NULL,
    account_code VARCHAR(64) NOT NULL,
    direction ENUM('D','C') NOT NULL,
    amount_cents BIGINT NOT NULL,
    KEY idx_wlt_pay_entries_txn (txn_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wlt_token_txns (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    txn_no VARCHAR(64) NOT NULL,
    type VARCHAR(32) NOT NULL,
    ref_type VARCHAR(32) NOT NULL,
    ref_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_wlt_token_txns_no (txn_no),
    UNIQUE KEY uk_wlt_token_txns_idem (idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wlt_token_entries (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    txn_id BIGINT NOT NULL,
    account_code VARCHAR(64) NOT NULL,
    direction ENUM('D','C') NOT NULL,
    amount_credits BIGINT NOT NULL,
    KEY idx_wlt_token_entries_txn (txn_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
