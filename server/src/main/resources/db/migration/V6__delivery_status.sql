ALTER TABLE bridge_outbox ADD COLUMN last_error varchar(100);
CREATE INDEX job_due ON device(lifecycle,next_due);
