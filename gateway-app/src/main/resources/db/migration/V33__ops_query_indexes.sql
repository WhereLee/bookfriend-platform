-- OPS-22: support the ops overview aggregates (refunded amount by status+time, requests by time).
CREATE INDEX idx_refund_orders_status_created ON refund_orders(status, created_at);
CREATE INDEX idx_chat_requests_created ON chat_requests(created_at);
