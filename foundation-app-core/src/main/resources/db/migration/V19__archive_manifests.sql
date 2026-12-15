CREATE TABLE common_archive_manifests (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    archive_type VARCHAR(64) NOT NULL,
    file_path VARCHAR(512) NOT NULL,
    row_count BIGINT NOT NULL,
    sha256 CHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL,
    KEY idx_common_archive_type (archive_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
