


DELETE b FROM cat_books b
    JOIN cat_books keep ON keep.upload_id = b.upload_id AND keep.id < b.id;

ALTER TABLE cat_books ADD UNIQUE KEY uk_cat_books_upload (upload_id);


ALTER TABLE acct_refresh_tokens ADD KEY idx_acct_refresh_expires (expires_at);
