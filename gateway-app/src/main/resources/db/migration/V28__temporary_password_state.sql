-- D5 / AUTH-NEW-3 / OPS-6: OPS-issued temporary passwords are one-time and expire after 24h,
-- and force the reader to choose a new password before using the account normally.
ALTER TABLE users
    ADD COLUMN must_change_password TINYINT(1) NOT NULL DEFAULT 0 AFTER token_version,
    ADD COLUMN pwd_expires_at DATETIME(3) NULL AFTER must_change_password;
