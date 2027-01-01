-- SUP-10 (tail): reader reminder 24h before auto-close + TICKET_CLOSE_SOON notification kind.
ALTER TABLE support_tickets ADD COLUMN close_reminder_at DATETIME(3) NULL AFTER closed_at;

ALTER TABLE notifications DROP CHECK chk_notifications_kind;
ALTER TABLE notifications ADD CONSTRAINT chk_notifications_kind CHECK (
    kind IN ('LOW_BALANCE', 'PAYMENT_OK', 'GRANT', 'RECON_DIFF', 'QUOTA_WARN', 'RENEWAL_UPCOMING',
             'RENEWAL_FAILED', 'RENEWAL_GRACE', 'SUBSCRIPTION_EXPIRED', 'REFUND_OK',
             'RENEWAL_AFTER_CANCEL', 'TICKET_REPLY', 'TICKET_RESOLVED', 'TICKET_CLOSE_SOON')
);
