-- PAY-12: grace-entry notifications get their own kind instead of reusing RENEWAL_FAILED.
ALTER TABLE notifications DROP CHECK chk_notifications_kind;
ALTER TABLE notifications ADD CONSTRAINT chk_notifications_kind CHECK (
    kind IN ('LOW_BALANCE', 'PAYMENT_OK', 'GRANT', 'RECON_DIFF', 'QUOTA_WARN', 'RENEWAL_UPCOMING',
             'RENEWAL_FAILED', 'RENEWAL_GRACE', 'SUBSCRIPTION_EXPIRED', 'REFUND_OK',
             'RENEWAL_AFTER_CANCEL', 'TICKET_REPLY', 'TICKET_RESOLVED')
);
