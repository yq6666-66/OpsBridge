-- V1 stock rows retain the main warehouse's physical quantities.
-- The application backfills warehouse valuation transactionally from ordered entries.
CREATE TABLE stock_book (
    warehouse varchar(8) NOT NULL,
    part_code varchar(50) NOT NULL,
    qty bigint NOT NULL CHECK(qty >= 0),
    amount decimal(30,2) NOT NULL CHECK(amount >= 0),
    PRIMARY KEY(warehouse, part_code),
    FOREIGN KEY(part_code) REFERENCES part(code)
);
CREATE TABLE stock_aux_bin (
    part_code varchar(50) NOT NULL,
    bin varchar(30) NOT NULL,
    qty int NOT NULL CHECK(qty >= 0),
    threshold int NOT NULL DEFAULT 0,
    PRIMARY KEY(part_code,bin),
    FOREIGN KEY(part_code) REFERENCES part(code)
);
CREATE TABLE stock_supplier (
    id bigint AUTO_INCREMENT PRIMARY KEY,
    name varchar(100) NOT NULL,
    part_code varchar(50) NOT NULL,
    quote decimal(14,2) NOT NULL,
    lead_days int NOT NULL,
    enabled boolean NOT NULL,
    UNIQUE(name,part_code),
    FOREIGN KEY(part_code) REFERENCES part(code)
);
CREATE TABLE stock_movement (
    id bigint AUTO_INCREMENT PRIMARY KEY,
    warehouse varchar(8) NOT NULL,
    voucher varchar(64) NOT NULL,
    part_code varchar(50) NOT NULL,
    bin varchar(30) NOT NULL,
    delta int NOT NULL,
    amount decimal(30,2) NOT NULL,
    kind varchar(20) NOT NULL,
    order_id bigint,
    supplier_id bigint,
    actor varchar(64) NOT NULL,
    created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(warehouse,voucher,part_code,bin),
    FOREIGN KEY(order_id) REFERENCES work_order(id),
    FOREIGN KEY(supplier_id) REFERENCES stock_supplier(id)
);
CREATE INDEX idx_stock_order ON stock_movement(order_id,kind);
CREATE INDEX idx_stock_history ON stock_movement(warehouse,part_code,created_at);
CREATE TABLE stock_return (
    id bigint AUTO_INCREMENT PRIMARY KEY,
    issue_line_id bigint NOT NULL,
    qty int NOT NULL CHECK(qty>0),
    applicant varchar(50) NOT NULL,
    voucher varchar(64) UNIQUE,
    receiver varchar(50),
    created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY(issue_line_id) REFERENCES stock_movement(id)
);
CREATE TABLE stock_take (
    id bigint AUTO_INCREMENT PRIMARY KEY,
    warehouse varchar(8) NOT NULL,
    part_code varchar(50) NOT NULL,
    bin varchar(30) NOT NULL,
    expected int NOT NULL,
    actual int,
    actor varchar(50) NOT NULL,
    status varchar(20) NOT NULL,
    reviewer varchar(50),
    note varchar(500),
    voucher varchar(64) UNIQUE,
    created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY(part_code) REFERENCES part(code)
);
CREATE INDEX idx_stock_freeze ON stock_take(warehouse,part_code,bin,status);
CREATE TABLE labor_entry (
    id bigint AUTO_INCREMENT PRIMARY KEY,
    order_id bigint NOT NULL UNIQUE,
    actor varchar(50) NOT NULL,
    hours decimal(8,2) NOT NULL,
    rate decimal(14,2),
    reviewer varchar(50),
    created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_at timestamp NULL,
    FOREIGN KEY(order_id) REFERENCES work_order(id)
);
