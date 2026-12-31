-- V7: subscription renewal closure (purpose, auto-debit agreement, grace state) and new notification kinds.

ALTER TABLE payment_orders
    ADD COLUMN purpose VARCHAR(16) NOT NULL DEFAULT 'PURCHASE' AFTER product_type,
    ADD CONSTRAINT chk_payment_orders_purpose CHECK (purpose IN ('PURCHASE', 'RENEWAL'));

ALTER TABLE subscriptions
    ADD COLUMN auto_debit_agreement_no VARCHAR(64) NULL AFTER auto_renew,
    ADD COLUMN grace_until DATETIME(3) NULL AFTER auto_debit_agreement_no,
    ADD COLUMN renewal_failures INT NOT NULL DEFAULT 0 AFTER grace_until;

ALTER TABLE notifications DROP CHECK chk_notifications_kind;
ALTER TABLE notifications ADD CONSTRAINT chk_notifications_kind CHECK (
    kind IN ('LOW_BALANCE', 'PAYMENT_OK', 'GRANT', 'RECON_DIFF', 'QUOTA_WARN', 'RENEWAL_UPCOMING',
             'RENEWAL_FAILED', 'SUBSCRIPTION_EXPIRED', 'REFUND_OK')
);
