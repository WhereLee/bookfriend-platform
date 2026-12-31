-- Session metadata for reader self-service: change password, list/revoke devices.
-- Additive only; existing rows keep NULL metadata (rendered as unknown device).
ALTER TABLE refresh_tokens
    ADD COLUMN client_name VARCHAR(64) NULL,
    ADD COLUMN user_agent VARCHAR(255) NULL,
    ADD COLUMN last_seen_at DATETIME(3) NULL;
