CREATE TABLE link_imports (
 id CHAR(36) PRIMARY KEY, user_id BIGINT NOT NULL,
 source TEXT NULL, fingerprint CHAR(64) NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'QUEUED',
 media_id BIGINT NULL, owner_token CHAR(36) NULL, attempts INT NOT NULL DEFAULT 0,
 available DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 created DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 expires DATETIME(3) NOT NULL,
 UNIQUE KEY active_import(user_id,fingerprint),
 KEY idx_import_ready(state,available),
 KEY idx_import_expiry(expires),
 KEY idx_import_media(media_id)
) ENGINE=InnoDB;

CREATE TABLE import_uploads (
 token CHAR(36) PRIMARY KEY,
 due DATETIME(3) NOT NULL,
 KEY idx_import_upload_due(due)
) ENGINE=InnoDB;
