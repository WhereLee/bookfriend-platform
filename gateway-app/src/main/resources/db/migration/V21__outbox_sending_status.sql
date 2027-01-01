-- PAY-2: relay claims rows as SENDING in a short transaction, publishes outside the DB
-- transaction, then settles the row in another short transaction.
ALTER TABLE outbox_events DROP CHECK chk_outbox_events_status;
ALTER TABLE outbox_events
    ADD CONSTRAINT chk_outbox_events_status CHECK (status IN ('PENDING', 'SENDING', 'PUBLISHED', 'FAILED'));
