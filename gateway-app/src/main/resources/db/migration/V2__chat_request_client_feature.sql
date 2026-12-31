-- M1: optional client feature tag from header X-BF-Client-Feature (e.g. memory-extract).
-- Label only: no impact on pricing; never stores prompt/response content.
ALTER TABLE chat_requests
    ADD COLUMN client_feature VARCHAR(64) NULL AFTER token_id;
