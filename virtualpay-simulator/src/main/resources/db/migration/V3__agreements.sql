-- VirtualPay simulator schema v3: auto-renew agreements (signed on the cashier page, debited by the merchant).

CREATE TABLE vp_agreements (
    id BIGINT NOT NULL AUTO_INCREMENT,
    agreement_no VARCHAR(48) NOT NULL,
    app_id VARCHAR(32) NOT NULL,
    out_user_id VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'SIGNED',
    created_at DATETIME(3) NOT NULL,
    cancelled_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_vp_agreements_no (agreement_no),
    KEY idx_vp_agreements_app_user (app_id, out_user_id, status),
    CONSTRAINT chk_vp_agreements_status CHECK (status IN ('SIGNED', 'CANCELLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE vp_trades
    ADD COLUMN agreement_out_user_id VARCHAR(64) NULL AFTER notify_url,
    ADD COLUMN agreement_no VARCHAR(48) NULL AFTER agreement_out_user_id,
    ADD KEY idx_vp_trades_agreement (agreement_no);
