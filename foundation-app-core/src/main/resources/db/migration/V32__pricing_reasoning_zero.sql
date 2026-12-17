INSERT INTO qt_pricing_rules
    (provider, model, input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
     cached_credits_per_k, effective_from, active, created_at)
VALUES
    ('mimo', 'mimo-v2.6-flash', 1, 2, 0, 0, '2026-01-02 00:00:00', TRUE, UTC_TIMESTAMP(3)),
    ('mimo', 'mimo-v2.6-pro', 4, 8, 0, 0, '2026-01-02 00:00:00', TRUE, UTC_TIMESTAMP(3)),
    ('deepseek', 'deepseek-flash', 1, 2, 0, 0, '2026-01-02 00:00:00', TRUE, UTC_TIMESTAMP(3)),
    ('deepseek', 'deepseek-v4-pro', 4, 8, 0, 0, '2026-01-02 00:00:00', TRUE, UTC_TIMESTAMP(3)),
    ('default', 'default', 1, 2, 0, 0, '2026-01-02 00:00:00', TRUE, UTC_TIMESTAMP(3));

UPDATE qt_pricing_rules
SET active = FALSE
WHERE active = TRUE
  AND effective_from = '2026-01-01 00:00:00'
  AND ((provider = 'mimo' AND model = 'mimo-v2.6-flash')
    OR (provider = 'mimo' AND model = 'mimo-v2.6-pro')
    OR (provider = 'deepseek' AND model = 'deepseek-flash')
    OR (provider = 'deepseek' AND model = 'deepseek-v4-pro')
    OR (provider = 'default' AND model = 'default'));
