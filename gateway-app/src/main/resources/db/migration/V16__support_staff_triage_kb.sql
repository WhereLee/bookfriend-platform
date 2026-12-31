-- L1 deterministic intelligence for support tickets:
--   * support_staff: on-duty rota/capacity for human staff (ops accounts); dispatch & claim.
--   * support_tickets: triage outputs (priority / tags / rule / duplicate hint), dispatch timestamps,
--     reopen counter and escalation stamp. Priority is editable by ops (priority_source = RULE/OPS).
--   * kb_articles: self-service knowledge base with keyword scoring and helpful counters.
CREATE TABLE support_staff (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    categories VARCHAR(64) NOT NULL DEFAULT '',
    max_open INT NOT NULL DEFAULT 20,
    on_duty TINYINT(1) NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_support_staff_user (user_id),
    CONSTRAINT chk_support_staff_max_open CHECK (max_open BETWEEN 1 AND 200)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

ALTER TABLE support_tickets
    ADD COLUMN priority VARCHAR(4) NOT NULL DEFAULT 'P2',
    ADD COLUMN priority_source VARCHAR(8) NOT NULL DEFAULT 'RULE',
    ADD COLUMN tags VARCHAR(255) NOT NULL DEFAULT '',
    ADD COLUMN triage_rule VARCHAR(64) NULL,
    ADD COLUMN possible_duplicate_of VARCHAR(32) NULL,
    ADD COLUMN escalated_at DATETIME(3) NULL,
    ADD COLUMN assigned_at DATETIME(3) NULL,
    ADD COLUMN reopen_count INT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_support_tickets_priority CHECK (priority IN ('P1', 'P2', 'P3')),
    ADD CONSTRAINT chk_support_tickets_priority_source CHECK (priority_source IN ('RULE', 'OPS'));

CREATE TABLE kb_articles (
    id BIGINT NOT NULL AUTO_INCREMENT,
    slug VARCHAR(64) NOT NULL,
    title VARCHAR(120) NOT NULL,
    body_md VARCHAR(4000) NOT NULL,
    tags VARCHAR(255) NOT NULL DEFAULT '',
    status VARCHAR(12) NOT NULL DEFAULT 'PUBLISHED',
    helpful_count INT NOT NULL DEFAULT 0,
    unhelpful_count INT NOT NULL DEFAULT 0,
    created_by BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_kb_articles_slug (slug),
    CONSTRAINT chk_kb_articles_status CHECK (status IN ('PUBLISHED', 'DRAFT'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
