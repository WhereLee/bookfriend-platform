-- Pre-work for the intelligent ticket system (L0 foundation):
--   1) SLA clocks on support_tickets: first-response / resolution due times, first response time,
--      and the two breach timestamps stamped once by the SLA scan job.
--   2) Ticket-linked refund reference: a ticket resolved as REFUNDED must point at a real refund.
--   3) Reader attachments (evidence): small files stored in-row (<= 2 MB), served only to the
--      ticket owner or an ops operator; downloads are nosniff + attachment-disposition.
ALTER TABLE support_tickets
    ADD COLUMN first_response_due_at DATETIME(3) NULL,
    ADD COLUMN resolve_due_at DATETIME(3) NULL,
    ADD COLUMN first_responded_at DATETIME(3) NULL,
    ADD COLUMN first_response_breached_at DATETIME(3) NULL,
    ADD COLUMN resolve_breached_at DATETIME(3) NULL,
    ADD COLUMN refund_no VARCHAR(40) NULL;

CREATE TABLE support_ticket_attachments (
    id BIGINT NOT NULL AUTO_INCREMENT,
    ticket_id BIGINT NOT NULL,
    uploader_role VARCHAR(8) NOT NULL,
    uploader_id BIGINT NOT NULL,
    file_name VARCHAR(120) NOT NULL,
    content_type VARCHAR(64) NOT NULL,
    size_bytes INT NOT NULL,
    sha256 CHAR(64) NOT NULL,
    content MEDIUMBLOB NOT NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_support_ticket_attachments_ticket (ticket_id, id),
    CONSTRAINT chk_support_ticket_attachments_role CHECK (uploader_role IN ('READER', 'OPS'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
