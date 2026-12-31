-- VirtualPay simulator schema v1 (M0). Owned by virtualpay-simulator; the gateway app has no access.

CREATE TABLE vp_apps (
    app_id VARCHAR(32) NOT NULL,
    merchant_name VARCHAR(64) NOT NULL,
    merchant_public_key_pem TEXT NOT NULL,
    notify_allowed_host VARCHAR(255) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (app_id),
    CONSTRAINT chk_vp_apps_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE vp_platform_keys (
    kid VARCHAR(32) NOT NULL,
    public_key_pem TEXT NOT NULL,
    private_key_ciphertext VARBINARY(2048) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    activated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (kid)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE vp_trades (
    id BIGINT NOT NULL AUTO_INCREMENT,
    trade_no VARCHAR(48) NOT NULL,
    app_id VARCHAR(32) NOT NULL,
    out_trade_no VARCHAR(40) NOT NULL,
    amount_fen BIGINT NOT NULL,
    subject VARCHAR(128) NOT NULL,
    notify_url VARCHAR(512) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'CREATED',
    expire_at DATETIME(3) NOT NULL,
    paid_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_vp_trades_trade_no (trade_no),
    UNIQUE KEY uk_vp_trades_app_out_trade (app_id, out_trade_no),
    KEY idx_vp_trades_status_expire (status, expire_at),
    CONSTRAINT chk_vp_trades_amount CHECK (amount_fen > 0),
    CONSTRAINT chk_vp_trades_status CHECK (status IN ('CREATED', 'PAID', 'CLOSED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE vp_refund_trades (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_no VARCHAR(48) NOT NULL,
    trade_no VARCHAR(48) NOT NULL,
    app_id VARCHAR(32) NOT NULL,
    out_refund_no VARCHAR(40) NOT NULL,
    amount_fen BIGINT NOT NULL,
    reason VARCHAR(255) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PROCESSING',
    created_at DATETIME(3) NOT NULL,
    finished_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_vp_refund_trades_refund_no (refund_no),
    UNIQUE KEY uk_vp_refund_trades_app_out_refund (app_id, out_refund_no),
    KEY idx_vp_refund_trades_trade_status (trade_no, status),
    CONSTRAINT chk_vp_refund_trades_amount CHECK (amount_fen > 0),
    CONSTRAINT chk_vp_refund_trades_status CHECK (status IN ('PROCESSING', 'SUCCESS', 'FAILED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE vp_notify_tasks (
    id BIGINT NOT NULL AUTO_INCREMENT,
    notify_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(24) NOT NULL,
    trade_no VARCHAR(48) NOT NULL,
    refund_no VARCHAR(48) NULL,
    payload_json JSON NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 10,
    next_retry_at DATETIME(3) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    last_http_status INT NULL,
    last_response VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_vp_notify_tasks_notify_id (notify_id),
    KEY idx_vp_notify_tasks_status_next (status, next_retry_at),
    CONSTRAINT chk_vp_notify_tasks_status CHECK (status IN ('PENDING', 'SUCCESS', 'DEAD'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE vp_nonces (
    nonce VARCHAR(64) NOT NULL,
    app_id VARCHAR(32) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (nonce),
    KEY idx_vp_nonces_created (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE vp_bills (
    bill_date DATE NOT NULL,
    content_json JSON NOT NULL,
    checksum CHAR(64) NOT NULL,
    generated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (bill_date)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
