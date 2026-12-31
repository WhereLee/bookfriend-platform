-- P2-2: next-period plan change (D2: effective at the next rollover, no proration, no refund).
-- The reader keeps the current plan's benefits and balance until the next renewal is fulfilled;
-- that renewal (manual or auto-debit) charges the pending plan and switches the subscription.
ALTER TABLE subscriptions
    ADD COLUMN pending_plan_id BIGINT NULL AFTER agreement_cancel_last_attempt_at,
    ADD COLUMN pending_plan_requested_at DATETIME(3) NULL AFTER pending_plan_id;
