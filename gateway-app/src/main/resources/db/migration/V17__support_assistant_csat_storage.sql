-- L2 assistant + D4 CSAT + D2 pluggable attachment storage:
--   * assistant_runs: audit trail for every generated summary/draft/action list (provider + evidence).
--   * support_ticket_messages.assistant_run_id: a reply sent by adopting a draft records its run.
--   * support_tickets.satisfaction: reader rating of a resolved/closed ticket (1 satisfied, 0 not).
--   * support_ticket_attachments: content moves out of the row when storage = 'FILE'; the file name
--     in `storage_key` points into the configured attachment directory.
CREATE TABLE assistant_runs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    ticket_id BIGINT NOT NULL,
    kind VARCHAR(12) NOT NULL,
    provider VARCHAR(16) NOT NULL,
    model VARCHAR(64) NULL,
    degraded TINYINT(1) NOT NULL DEFAULT 0,
    evidence_refs JSON NULL,
    output_json JSON NOT NULL,
    status VARCHAR(12) NOT NULL,
    latency_ms INT NULL,
    created_by BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_assistant_runs_ticket (ticket_id, id),
    CONSTRAINT chk_assistant_runs_kind CHECK (kind IN ('SUMMARY', 'DRAFT', 'ACTIONS')),
    CONSTRAINT chk_assistant_runs_status CHECK (status IN ('OK', 'FALLBACK')),
    CONSTRAINT chk_assistant_runs_provider CHECK (provider IN ('TEMPLATE', 'LLM'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE support_ticket_messages
    ADD COLUMN assistant_run_id BIGINT NULL;

ALTER TABLE support_tickets
    ADD COLUMN satisfaction TINYINT NULL,
    ADD COLUMN satisfaction_note VARCHAR(500) NULL,
    ADD COLUMN rated_at DATETIME(3) NULL,
    ADD CONSTRAINT chk_support_tickets_satisfaction CHECK (satisfaction IS NULL OR satisfaction IN (0, 1));

ALTER TABLE support_ticket_attachments
    MODIFY COLUMN content MEDIUMBLOB NULL,
    ADD COLUMN storage VARCHAR(8) NOT NULL DEFAULT 'DB',
    ADD COLUMN storage_key VARCHAR(128) NULL,
    ADD CONSTRAINT chk_support_ticket_attachments_storage CHECK (storage IN ('DB', 'FILE'));
