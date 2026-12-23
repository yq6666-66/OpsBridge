CREATE TABLE staff (
 username varchar(50) PRIMARY KEY, name varchar(60) NOT NULL, role_code varchar(20) NOT NULL,
 department varchar(50) NOT NULL, enabled boolean NOT NULL DEFAULT TRUE,
 password_hash varchar(100) NOT NULL, must_change boolean NOT NULL DEFAULT FALSE, auth_version int NOT NULL DEFAULT 1
);
CREATE TABLE category (name varchar(50) PRIMARY KEY, enabled boolean NOT NULL);
CREATE TABLE device (
 code varchar(50) PRIMARY KEY, name varchar(100) NOT NULL, model varchar(100) NOT NULL,
 area varchar(60) NOT NULL, status varchar(20) NOT NULL, enabled_on date NOT NULL
);
CREATE TABLE part (
 code varchar(50) PRIMARY KEY, name varchar(100) NOT NULL, category varchar(50) NOT NULL,
 spec varchar(80) NOT NULL, unit varchar(10) NOT NULL
);
CREATE TABLE stock (
 part_code varchar(50) NOT NULL, bin varchar(30) NOT NULL, qty int NOT NULL CHECK(qty>=0),
 threshold int NOT NULL, PRIMARY KEY(part_code,bin), FOREIGN KEY(part_code) REFERENCES part(code)
);
CREATE TABLE stock_ledger (
 id bigint AUTO_INCREMENT PRIMARY KEY, voucher varchar(64) NOT NULL, part_code varchar(50) NOT NULL,
 bin varchar(30) NOT NULL, delta int NOT NULL, price decimal(14,2), kind varchar(24) NOT NULL,
 actor varchar(64) NOT NULL, created_at timestamp DEFAULT CURRENT_TIMESTAMP,
 UNIQUE (voucher,part_code,bin)
);
CREATE TABLE inspection_task (
 id bigint AUTO_INCREMENT PRIMARY KEY, device_code varchar(50) NOT NULL, assignee varchar(50) NOT NULL,
 period varchar(10) NOT NULL, status varchar(20) NOT NULL DEFAULT '待巡检', remark varchar(800),
 FOREIGN KEY(device_code) REFERENCES device(code), UNIQUE(device_code,period)
);
CREATE TABLE work_order (
 id bigint AUTO_INCREMENT PRIMARY KEY, no varchar(50) NOT NULL UNIQUE, device_code varchar(50) NOT NULL,
 description varchar(800) NOT NULL, category varchar(50) NOT NULL, status varchar(20) NOT NULL,
 reporter varchar(50) NOT NULL, assignee varchar(50), version int NOT NULL DEFAULT 1,
 created_at timestamp DEFAULT CURRENT_TIMESTAMP, task_id bigint UNIQUE,
 FOREIGN KEY(device_code) REFERENCES device(code), FOREIGN KEY(task_id) REFERENCES inspection_task(id)
);
CREATE TABLE order_event (
 id bigint AUTO_INCREMENT PRIMARY KEY, order_id bigint NOT NULL, actor varchar(50) NOT NULL, action varchar(24) NOT NULL,
 note varchar(1000) NOT NULL, created_at timestamp DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(order_id) REFERENCES work_order(id)
);
CREATE TABLE picking (
 id bigint AUTO_INCREMENT PRIMARY KEY, order_id bigint NOT NULL, applicant varchar(50) NOT NULL,
 status varchar(20) NOT NULL DEFAULT '待审批', issue_no varchar(64) UNIQUE, FOREIGN KEY(order_id) REFERENCES work_order(id)
);
CREATE TABLE picking_item (
 picking_id bigint NOT NULL, part_code varchar(50) NOT NULL, bin varchar(30) NOT NULL, qty int NOT NULL CHECK(qty>0),
 PRIMARY KEY(picking_id,part_code,bin), FOREIGN KEY(picking_id) REFERENCES picking(id),
 FOREIGN KEY(part_code,bin) REFERENCES stock(part_code,bin)
);
CREATE TABLE inbox (
 id bigint AUTO_INCREMENT PRIMARY KEY, username varchar(50) NOT NULL, title varchar(250) NOT NULL,
 order_id bigint, ref varchar(80) NOT NULL, done boolean NOT NULL DEFAULT FALSE, seen boolean NOT NULL DEFAULT FALSE,
 created_at timestamp DEFAULT CURRENT_TIMESTAMP, INDEX inbox_user(username,done)
);
CREATE TABLE operation_log (
 actor varchar(50) NOT NULL, op_key varchar(80) NOT NULL, signature varchar(64) NOT NULL,
 route varchar(200) NOT NULL, result_text varchar(1500), request_id varchar(40) NOT NULL,
 created_at timestamp DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(actor,op_key)
);
CREATE TABLE audit_log (
 id bigint AUTO_INCREMENT PRIMARY KEY, actor varchar(50) NOT NULL, request_id varchar(40) NOT NULL,
 route varchar(200) NOT NULL, status int NOT NULL, created_at timestamp DEFAULT CURRENT_TIMESTAMP
);
