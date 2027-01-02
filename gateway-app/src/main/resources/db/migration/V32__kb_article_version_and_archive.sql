-- SUP-21: optimistic locking for KB article edits + ARCHIVED lifecycle status.
ALTER TABLE kb_articles ADD COLUMN version INT NOT NULL DEFAULT 0 AFTER unhelpful_count;
ALTER TABLE kb_articles DROP CHECK chk_kb_articles_status;
ALTER TABLE kb_articles ADD CONSTRAINT chk_kb_articles_status CHECK (status IN ('PUBLISHED', 'DRAFT', 'ARCHIVED'));
