-- Access-token revocation: bumping token_version invalidates every outstanding access JWT of the
-- account (checked on each verification together with users.status / role).
ALTER TABLE users ADD COLUMN token_version INT NOT NULL DEFAULT 0 AFTER password_hash;
