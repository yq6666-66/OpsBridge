-- Source of truth for current location remains device. Older orders retain their first location.
CREATE TABLE asset_order_origin (
  order_id bigint PRIMARY KEY,
  site_code varchar(24) NOT NULL,
  area varchar(60) NOT NULL,
  FOREIGN KEY(order_id) REFERENCES work_order(id)
);

CREATE TABLE asset_relocation (
  id bigint AUTO_INCREMENT PRIMARY KEY,
  device_code varchar(50) NOT NULL,
  site_code varchar(24) NOT NULL,
  from_area varchar(60) NOT NULL,
  to_area varchar(60) NOT NULL,
  reason varchar(240) NOT NULL,
  actor varchar(50) NOT NULL,
  moved_at timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  KEY device_moves(device_code,id),
  FOREIGN KEY(device_code) REFERENCES device(code),
  CHECK(from_area<>to_area)
);

CREATE TABLE asset_profile (
  id bigint AUTO_INCREMENT PRIMARY KEY,
  device_code varchar(50) NOT NULL,
  serial_no varchar(80) NOT NULL,
  warranty_until date NOT NULL,
  capitalized_on date NOT NULL,
  cost decimal(14,2) NOT NULL,
  residual decimal(14,2) NOT NULL,
  useful_months int NOT NULL,
  actor varchar(50) NOT NULL,
  saved_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY profile_versions(device_code,id),
  FOREIGN KEY(device_code) REFERENCES device(code),
  CHECK(cost>0 AND residual>=0 AND residual<=cost AND useful_months BETWEEN 1 AND 600)
);

CREATE TABLE asset_image (
  id bigint AUTO_INCREMENT PRIMARY KEY,
  device_code varchar(50) NOT NULL,
  label varchar(100) NOT NULL,
  media_type varchar(16) NOT NULL,
  digest char(64) NOT NULL,
  content mediumblob NOT NULL,
  actor varchar(50) NOT NULL,
  stored_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(device_code,digest),
  FOREIGN KEY(device_code) REFERENCES device(code)
);

CREATE TABLE asset_command (
  id bigint AUTO_INCREMENT PRIMARY KEY,
  actor varchar(50) NOT NULL,
  request_key varchar(80) NOT NULL,
  device_code varchar(50) NOT NULL,
  operation varchar(24) NOT NULL,
  payload_hash char(64) NOT NULL,
  record_id bigint NOT NULL,
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(actor,request_key),
  FOREIGN KEY(device_code) REFERENCES device(code)
);
