-- M4: store only the last 4 characters of the upstream API key for masked display in ops APIs.
-- The AES-GCM ciphertext remains the only full representation of the key.
ALTER TABLE upstream_channels
    ADD COLUMN api_key_last4 VARCHAR(8) NULL AFTER api_key_kid;
