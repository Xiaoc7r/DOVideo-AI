CREATE TABLE transcription_jobs (
 media_id BIGINT PRIMARY KEY,
 created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;

CREATE TABLE media_cleanup (
 media_id BIGINT PRIMARY KEY,
 paths JSON NOT NULL,
 next_attempt DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 attempts INT NOT NULL DEFAULT 0,
 KEY idx_cleanup_retry (next_attempt)
) ENGINE=InnoDB;
