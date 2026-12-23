-- A short, per-template lock serializes preview replacement and commit decisions.
CREATE TABLE import_gate (
    template_type VARCHAR(20) PRIMARY KEY
);
INSERT INTO import_gate(template_type) VALUES ('DEVICE'), ('PART'), ('OPENING');

CREATE TABLE import_batch (
    batch_id VARCHAR(40) PRIMARY KEY,
    operator_name VARCHAR(64) NOT NULL,
    template_type VARCHAR(20) NOT NULL,
    template_version VARCHAR(10) NOT NULL,
    file_digest CHAR(64) NOT NULL,
    content MEDIUMBLOB NOT NULL,
    status VARCHAR(16) NOT NULL,
    version INT NOT NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    row_count INT NOT NULL,
    error_count INT NOT NULL,
    voucher_no VARCHAR(64) UNIQUE
);
CREATE INDEX ix_import_owner ON import_batch(operator_name, template_type, status);
CREATE TABLE import_error (
    batch_id VARCHAR(40) NOT NULL,
    sheet_name VARCHAR(64) NOT NULL,
    row_no INT NOT NULL,
    column_name VARCHAR(40) NOT NULL,
    raw_value VARCHAR(300) NOT NULL,
    reason VARCHAR(200) NOT NULL,
    suggestion VARCHAR(200) NOT NULL,
    FOREIGN KEY (batch_id) REFERENCES import_batch(batch_id)
);
CREATE INDEX ix_import_errors ON import_error(batch_id, row_no);
