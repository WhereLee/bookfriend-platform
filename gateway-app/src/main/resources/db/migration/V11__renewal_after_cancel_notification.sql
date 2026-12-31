-- P2-3 follow-up: explicit (never silent) reader notice when a renewal payment still completes
-- after the reader already cancelled auto-renew. No auto-refund: the notice tells the reader to
-- contact ops with the order number for an unused-period refund.
ALTER TABLE notifications DROP CHECK chk_notifications_kind;
ALTER TABLE notifications ADD CONSTRAINT chk_notifications_kind CHECK (
    kind IN ('LOW_BALANCE', 'PAYMENT_OK', 'GRANT', 'RECON_DIFF', 'QUOTA_WARN', 'RENEWAL_UPCOMING',
             'RENEWAL_FAILED', 'SUBSCRIPTION_EXPIRED', 'REFUND_OK', 'RENEWAL_AFTER_CANCEL')
);
