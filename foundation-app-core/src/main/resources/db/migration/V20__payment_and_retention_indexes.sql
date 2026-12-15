ALTER TABLE pay_payments
    ADD KEY idx_pay_payments_order_status (order_id, status);

ALTER TABLE common_consumed_events
    ADD KEY idx_common_consumed_at (consumed_at);

ALTER TABLE common_audit
    ADD KEY idx_common_audit_created (created_at);

ALTER TABLE recon_reports
    ADD KEY idx_recon_created (created_at);
