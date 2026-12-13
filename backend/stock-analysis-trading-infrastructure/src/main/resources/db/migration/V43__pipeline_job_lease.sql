-- V43: heartbeat lease for pipeline_jobs; startup only recovers truly stale RUNNING work.
ALTER TABLE pipeline_jobs ADD COLUMN heartbeat_at TIMESTAMPTZ;
UPDATE pipeline_jobs SET heartbeat_at = started_at WHERE status = 'RUNNING';
