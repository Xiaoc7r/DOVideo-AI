ALTER TABLE analysis_runs ADD COLUMN lease_until DATETIME(3) NULL,
  ADD INDEX idx_analysis_lease(lease_until, next_send);

CREATE TABLE analysis_latest (
 task_key VARCHAR(128) CHARACTER SET ascii PRIMARY KEY,
 media_id BIGINT NOT NULL,
 run_id CHAR(36) CHARACTER SET ascii NOT NULL UNIQUE,
 state VARCHAR(24) NOT NULL,
 revision BOOLEAN NOT NULL,
 tokens BIGINT NOT NULL DEFAULT 0,
 cost DECIMAL(24,12) NOT NULL DEFAULT 0,
 KEY idx_latest_media(media_id)
) ENGINE=InnoDB;
INSERT INTO analysis_latest(task_key,media_id,run_id,state,revision)
SELECT task_key,media_id,run_id,'ACTIVE',COALESCE(message->>'$.action'='REVISE_ANALYSIS',0)
FROM analysis_runs;

CREATE TABLE artifact_writes (
 id CHAR(36) PRIMARY KEY, media_id BIGINT NOT NULL,
 path VARCHAR(2048) NULL, due DATETIME(3) NOT NULL,
 KEY idx_artifact_due(due), KEY idx_artifact_media(media_id)
) ENGINE=InnoDB;
