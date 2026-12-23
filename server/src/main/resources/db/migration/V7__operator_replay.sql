ALTER TABLE bridge_outbox ADD COLUMN failures int NOT NULL DEFAULT 0;
ALTER TABLE config_revision ADD COLUMN request_id varchar(40);
CREATE INDEX changes_request ON config_revision(request_id);
CREATE INDEX audit_request ON audit_log(request_id);
