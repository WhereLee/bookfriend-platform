ALTER TABLE qt_usages
    ADD COLUMN source VARCHAR(16) NULL AFTER outcome,
    ADD COLUMN source_request_id VARCHAR(128) NULL AFTER source,
    ADD KEY idx_qt_usages_source_request (source, source_request_id);
