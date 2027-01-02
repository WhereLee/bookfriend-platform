-- SUP-11 / SUP-14 (H2a): reopen notification kind + assistant draft adoption claim columns.
ALTER TABLE notifications DROP CHECK chk_notifications_kind;
ALTER TABLE notifications ADD CONSTRAINT chk_notifications_kind CHECK (
    kind IN ('LOW_BALANCE', 'PAYMENT_OK', 'GRANT', 'RECON_DIFF', 'QUOTA_WARN', 'RENEWAL_UPCOMING',
             'RENEWAL_FAILED', 'RENEWAL_GRACE', 'SUBSCRIPTION_EXPIRED', 'REFUND_OK',
             'RENEWAL_AFTER_CANCEL', 'TICKET_REPLY', 'TICKET_RESOLVED', 'TICKET_CLOSE_SOON',
             'TICKET_REOPENED')
);

ALTER TABLE assistant_runs
    ADD COLUMN adopted_at DATETIME(3) NULL AFTER status,
    ADD COLUMN adopted_by BIGINT NULL AFTER adopted_at;
