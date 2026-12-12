CREATE TABLE analysis_runs (
  task_key VARCHAR(128) CHARACTER SET ascii PRIMARY KEY,
  run_id CHAR(36) CHARACTER SET ascii NOT NULL UNIQUE,
  media_id BIGINT NOT NULL,
  message JSON NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  next_send DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_next_send (next_send),
  KEY idx_run_media (media_id)
) ENGINE=InnoDB;
