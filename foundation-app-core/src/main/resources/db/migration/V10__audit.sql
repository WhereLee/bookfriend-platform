CREATE TABLE common_audit (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    actor_type VARCHAR(16) NOT NULL,
    actor_id BIGINT NOT NULL,
    action VARCHAR(64) NOT NULL,
    target_type VARCHAR(32) NOT NULL,
    target_id BIGINT NOT NULL,
    request_id VARCHAR(64) NULL,
    ip_hash VARCHAR(64) NULL,
    before_hash CHAR(64) NULL,
    after_hash CHAR(64) NULL,
    detail_json VARCHAR(4000) NULL,
    created_at DATETIME(3) NOT NULL,
    KEY idx_common_audit_target (target_type, target_id),
    KEY idx_common_audit_actor (actor_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
