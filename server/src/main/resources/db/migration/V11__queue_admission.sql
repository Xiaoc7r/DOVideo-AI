-- One narrow InnoDB lock per lane, held only while the durable job is admitted.
-- Occupancy is derived from jobs, so crashes and deletes cannot leak permits.
CREATE TABLE queue_admission (
    lane VARCHAR(24) CHARACTER SET ascii PRIMARY KEY
) ENGINE=InnoDB;

INSERT INTO queue_admission (lane) VALUES ('analysis'), ('transcription'), ('imports');
