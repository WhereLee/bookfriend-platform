CREATE TABLE ord_orders (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    order_no VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    product_snapshot_json VARCHAR(2000) NOT NULL,
    quantity INT NOT NULL,
    amount_cents BIGINT NOT NULL,
    status ENUM('CREATED','PENDING_PAYMENT','PAID','FULFILLED','REFUNDED','CLOSED') NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    paid_at DATETIME(3) NULL,
    closed_at DATETIME(3) NULL,
    refunded_at DATETIME(3) NULL,
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_ord_orders_no (order_no),
    UNIQUE KEY uk_ord_orders_idem (user_id, idempotency_key),
    KEY idx_ord_orders_user (user_id, created_at),
    KEY idx_ord_orders_timeout (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE ord_order_items (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    order_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    sku VARCHAR(64) NOT NULL,
    name VARCHAR(100) NOT NULL,
    token_amount BIGINT NOT NULL,
    quantity INT NOT NULL,
    unit_price_cents BIGINT NOT NULL,
    KEY idx_ord_order_items_order (order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
