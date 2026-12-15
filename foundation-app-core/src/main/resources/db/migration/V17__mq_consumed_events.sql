CREATE TABLE common_consumed_events (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    consumer_group VARCHAR(100) NOT NULL,
    event_id BIGINT NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    consumed_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_common_consumed_group_event (consumer_group, event_id),
    KEY idx_common_consumed_event (event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
