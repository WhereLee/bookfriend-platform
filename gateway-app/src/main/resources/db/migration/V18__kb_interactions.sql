-- Observability follow-up: log every knowledge-base search and helpfulness vote so the ops console
-- can report "self-service deflection" (a helpful vote followed by no new ticket in the window).
-- Rows are append-only analytics; user_id is null for callers without a reader identity.
CREATE TABLE kb_interactions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NULL,
    article_id BIGINT NULL,
    kind VARCHAR(16) NOT NULL,
    query_text VARCHAR(200) NULL,
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_kb_interactions_kind_created (kind, created_at),
    KEY idx_kb_interactions_user_created (user_id, created_at),
    CONSTRAINT chk_kb_interactions_kind CHECK (kind IN ('SEARCH', 'HELPFUL', 'UNHELPFUL'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
