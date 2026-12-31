-- M2: metering & estimation version recorded per request (see architecture §7.3).
ALTER TABLE chat_requests
    ADD COLUMN estimator_version VARCHAR(16) NULL AFTER usage_source;
