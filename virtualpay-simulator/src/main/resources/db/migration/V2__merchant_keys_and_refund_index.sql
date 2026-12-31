-- VirtualPay schema v2: versioned merchant verification keys (kid rotation) + refund scan index.

CREATE TABLE vp_merchant_keys (
    app_id VARCHAR(32) NOT NULL,
    kid VARCHAR(32) NOT NULL,
    public_key_pem TEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    activated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (app_id, kid),
    CONSTRAINT chk_vp_merchant_keys_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE vp_refund_trades
    ADD KEY idx_vp_refund_trades_status_created (status, created_at);

ALTER TABLE vp_platform_keys
    ADD COLUMN master_kid VARCHAR(32) NOT NULL DEFAULT 'v1' AFTER private_key_ciphertext;
