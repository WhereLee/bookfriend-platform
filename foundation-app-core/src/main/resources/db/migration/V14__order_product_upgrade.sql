ALTER TABLE ord_orders
    ADD COLUMN fulfilled_at DATETIME(3) NULL AFTER paid_at,
    ADD KEY idx_ord_orders_user_status (user_id, status, created_at),
    ADD KEY idx_ord_orders_status_created (status, created_at);

UPDATE ord_orders
SET fulfilled_at = updated_at
WHERE status = 'FULFILLED' AND fulfilled_at IS NULL;
