ALTER TABLE pay_refunds DROP KEY uk_pay_refunds_payment, ADD KEY idx_pay_refunds_payment (payment_id);

ALTER TABLE wlt_credit_lots ADD COLUMN refunded_credits BIGINT NOT NULL DEFAULT 0 AFTER consumed_credits;

ALTER TABLE fs_user_quotas ADD COLUMN limit_snapshot INT NOT NULL DEFAULT 0 AFTER used;

UPDATE fs_user_quotas q JOIN fs_activities a ON a.id = q.activity_id
    SET q.limit_snapshot = a.per_user_limit;

ALTER TABLE qt_pricing_rules ADD UNIQUE KEY uk_qt_pricing_model (provider, model, effective_from);

INSERT INTO qt_pricing_rules
    (provider, model, input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
     cached_credits_per_k, effective_from, active, created_at)
VALUES
    ('mimo', 'mimo-v2.6-flash', 1, 2, 2, 0, '2026-01-01 00:00:00', TRUE, '2026-01-01 00:00:00'),
    ('mimo', 'mimo-v2.6-pro', 4, 8, 8, 0, '2026-01-01 00:00:00', TRUE, '2026-01-01 00:00:00'),
    ('deepseek', 'deepseek-flash', 1, 2, 2, 0, '2026-01-01 00:00:00', TRUE, '2026-01-01 00:00:00'),
    ('deepseek', 'deepseek-v4-pro', 4, 8, 8, 0, '2026-01-01 00:00:00', TRUE, '2026-01-01 00:00:00');
