ALTER TABLE qt_reservations
    ADD COLUMN written_off_credits BIGINT NOT NULL DEFAULT 0 AFTER unbilled_credits,
    ADD KEY idx_qt_reservations_user_unbilled (user_id, unbilled_credits);

ALTER TABLE qt_usages
    ADD COLUMN written_off_credits BIGINT NOT NULL DEFAULT 0 AFTER unbilled_credits,
    ADD KEY idx_qt_usages_user_unbilled (user_id, unbilled_credits);

CREATE TABLE qta_credit_limits (
    user_id BIGINT PRIMARY KEY,
    credit_limit_credits BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME(3) NOT NULL,
    updated_by BIGINT NULL,
    CONSTRAINT ck_qta_credit_limits_nonnegative CHECK (credit_limit_credits >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wlt_unbilled_adjustments (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    batch_key VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    amount_credits BIGINT NOT NULL,
    reason VARCHAR(500) NOT NULL,
    operator_id BIGINT NOT NULL,
    detail_json MEDIUMTEXT NULL,
    created_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_wlt_unbilled_adjustments_batch (batch_key),
    KEY idx_wlt_unbilled_adjustments_user (user_id, created_at),
    CONSTRAINT ck_wlt_unbilled_adjustments_amount CHECK (amount_credits > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
