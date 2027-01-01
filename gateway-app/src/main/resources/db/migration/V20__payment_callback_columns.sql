-- Rejected callbacks record result codes such as REJECTED_REFUND_AMOUNT_MISMATCH (31 chars);
-- VARCHAR(24) could not hold them and failed inserts were previously swallowed.
ALTER TABLE payment_callbacks
    MODIFY event_type VARCHAR(64) NOT NULL,
    MODIFY result VARCHAR(64) NOT NULL;
