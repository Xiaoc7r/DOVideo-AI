CREATE TABLE IF NOT EXISTS media_uploads (
 upload_id CHAR(36) NOT NULL PRIMARY KEY,
 user_id BIGINT NOT NULL,
 part_count INT NOT NULL,
 media_id BIGINT NULL,
 cleanup_at TIMESTAMP NULL,
 KEY idx_upload_cleanup (cleanup_at),
 KEY idx_upload_owner (user_id, media_id)
) ENGINE=InnoDB;
