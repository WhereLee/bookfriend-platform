-- PAY-14: cross-instance mutex for scheduled maintenance jobs (one runner at a time per job).
CREATE TABLE job_locks (
    name VARCHAR(64) NOT NULL,
    locked_until DATETIME(3) NOT NULL,
    owner VARCHAR(128) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
