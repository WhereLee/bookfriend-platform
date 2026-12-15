ALTER TABLE ord_orders
    ADD COLUMN expires_at DATETIME(3) NULL AFTER created_at,
    ADD KEY idx_ord_orders_expiry (status, expires_at);

ALTER TABLE fs_activities
    ADD COLUMN payment_timeout_minutes INT NOT NULL DEFAULT 5 AFTER per_user_limit;

ALTER TABLE fs_allocations
    ADD COLUMN released_at DATETIME(3) NULL,
    ADD COLUMN release_reason VARCHAR(32) NULL;
