-- MONEY-NEW-3: explicit terminal states for late usage (closed without charge) and settlement failures.
ALTER TABLE chat_requests DROP CHECK chk_chat_requests_settle;
ALTER TABLE chat_requests ADD CONSTRAINT chk_chat_requests_settle CHECK (
    settle_status IN ('HELD', 'SETTLED', 'RELEASED', 'CLOSED_UNSETTLED', 'SETTLE_FAILED')
);
