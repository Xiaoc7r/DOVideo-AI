-- Relay generations are independent of consumer attempts and leases.
ALTER TABLE analysis_runs ADD COLUMN delivery_seq BIGINT NOT NULL DEFAULT 0;
