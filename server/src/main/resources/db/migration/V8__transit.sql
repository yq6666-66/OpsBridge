-- Leave the V1 WH01-only rows intact for rollback and reconcile by picking ID.
CREATE TABLE stock_east_bin (
 part_code varchar(50) NOT NULL, bin varchar(30) NOT NULL, qty int NOT NULL CHECK(qty>=0),
 threshold int NOT NULL DEFAULT 0, PRIMARY KEY(part_code,bin), FOREIGN KEY(part_code) REFERENCES part(code)
);
ALTER TABLE picking ADD COLUMN warehouse varchar(8) NOT NULL DEFAULT 'WH01';
ALTER TABLE picking ADD CONSTRAINT ck_pick_warehouse CHECK(warehouse IN ('WH01','WH02','WH03'));
CREATE TABLE picking_line (
 picking_id bigint NOT NULL, part_code varchar(50) NOT NULL, bin varchar(30) NOT NULL,
 qty int NOT NULL CHECK(qty>0), PRIMARY KEY(picking_id,part_code,bin),
 FOREIGN KEY(picking_id) REFERENCES picking(id), FOREIGN KEY(part_code) REFERENCES part(code)
);
INSERT INTO picking_line(picking_id,part_code,bin,qty) SELECT picking_id,part_code,bin,qty FROM picking_item;

CREATE TABLE stock_transit (
 id bigint AUTO_INCREMENT PRIMARY KEY,
 source varchar(8) NOT NULL, target varchar(8) NOT NULL,
 part_code varchar(50) NOT NULL, from_bin varchar(30) NOT NULL, to_bin varchar(30) NOT NULL,
 qty int NOT NULL CHECK(qty>0), received int NOT NULL DEFAULT 0,
 amount decimal(30,2) NOT NULL DEFAULT 0, received_amount decimal(30,2) NOT NULL DEFAULT 0,
 status varchar(20) NOT NULL DEFAULT '待审批', version int NOT NULL DEFAULT 1,
 applicant varchar(50) NOT NULL, approver varchar(50), sender varchar(50),
 ship_voucher varchar(64) UNIQUE, created_at timestamp DEFAULT CURRENT_TIMESTAMP,
 CHECK (received BETWEEN 0 AND qty), CHECK(received_amount BETWEEN 0 AND amount),
 CHECK ((source='WH03' AND target IN ('WH01','WH02')) OR (target='WH03' AND source IN ('WH01','WH02'))),
 FOREIGN KEY(part_code) REFERENCES part(code), INDEX idx_transit_open(status,id)
);
CREATE TABLE transit_event (
 id bigint AUTO_INCREMENT PRIMARY KEY, transfer_id bigint NOT NULL,
 version int NOT NULL, action varchar(20) NOT NULL, actor varchar(50) NOT NULL,
 qty int NOT NULL, amount decimal(30,2) NOT NULL, note varchar(500) NOT NULL,
 voucher varchar(64) UNIQUE, created_at timestamp DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(transfer_id) REFERENCES stock_transit(id), UNIQUE(transfer_id,version)
);
CREATE TABLE purchase_request (
 id bigint AUTO_INCREMENT PRIMARY KEY, warehouse varchar(8) NOT NULL, bin varchar(30) NOT NULL,
 supplier_id bigint NOT NULL, qty int NOT NULL CHECK(qty>0), price decimal(14,2) NOT NULL CHECK(price>=0),
 applicant varchar(50) NOT NULL, approver varchar(50), status varchar(20) NOT NULL DEFAULT '待审批',
 received int NOT NULL DEFAULT 0, version int NOT NULL DEFAULT 1,
 created_at timestamp DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(supplier_id) REFERENCES stock_supplier(id), CHECK(received BETWEEN 0 AND qty)
);
CREATE TABLE purchase_event (
 id bigint AUTO_INCREMENT PRIMARY KEY, purchase_id bigint NOT NULL, version int NOT NULL,
 action varchar(20) NOT NULL, actor varchar(50) NOT NULL, qty int NOT NULL,
 voucher varchar(64) UNIQUE, created_at timestamp DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(purchase_id) REFERENCES purchase_request(id), UNIQUE(purchase_id,version)
);
