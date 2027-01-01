-- SUP-19 / AUTH-11: one vote per (user, article). A repeated vote keeps the recorded kind;
-- switching kind moves the counter by one instead of inflating both counts.
CREATE TABLE kb_votes (
    user_id BIGINT NOT NULL,
    article_id BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (user_id, article_id),
    KEY idx_kb_votes_article (article_id),
    CONSTRAINT chk_kb_votes_kind CHECK (kind IN ('HELPFUL', 'UNHELPFUL'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- OPS-4: idempotency keys are bound to a request fingerprint; replaying a completed key with a
-- different payload is rejected instead of silently returning the earlier response.
ALTER TABLE idempotency_keys ADD COLUMN request_hash CHAR(64) NULL AFTER key_hash;
