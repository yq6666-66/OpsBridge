CREATE TABLE monitor_point (
  code varchar(40) PRIMARY KEY, device_code varchar(50) NOT NULL, metric varchar(50) NOT NULL,
  unit varchar(16) NOT NULL, pos_x int NOT NULL, pos_y int NOT NULL,
  last_cycle bigint, last_sample_ms bigint, latest decimal(18,5), last_rule int,
  direction int NOT NULL DEFAULT 0, consecutive int NOT NULL DEFAULT 0, active_id bigint,
  FOREIGN KEY (device_code) REFERENCES device(code),
  CHECK (pos_x BETWEEN 0 AND 100 AND pos_y BETWEEN 0 AND 100)
);
CREATE TABLE monitor_rule (
  point_code varchar(40) NOT NULL, revision int NOT NULL, starts bigint NOT NULL,
  min_value decimal(18,5) NOT NULL, max_value decimal(18,5) NOT NULL, cycles int NOT NULL,
  author varchar(50) NOT NULL, created_at timestamp DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY(point_code,revision), FOREIGN KEY(point_code) REFERENCES monitor_point(code),
  CHECK (min_value < max_value AND cycles BETWEEN 1 AND 60)
);
CREATE TABLE monitor_reading (
  point_code varchar(40) NOT NULL, message_id varchar(96) NOT NULL, sampled_ms bigint NOT NULL,
  received_ms bigint NOT NULL, amount decimal(18,5) NOT NULL, applied boolean NOT NULL,
  revision int NOT NULL, consecutive int NOT NULL, alarm_id bigint,
  PRIMARY KEY(point_code,message_id),
  FOREIGN KEY(point_code,revision) REFERENCES monitor_rule(point_code,revision)
);
CREATE INDEX monitor_history ON monitor_reading(point_code,sampled_ms);
CREATE TABLE monitor_alarm (
  id bigint AUTO_INCREMENT PRIMARY KEY, point_code varchar(40) NOT NULL, revision int NOT NULL,
  direction int NOT NULL, peak decimal(18,5) NOT NULL, first_ms bigint NOT NULL,
  last_ms bigint NOT NULL, restored_ms bigint, acknowledged_by varchar(50), acknowledged_ms bigint,
  checked_by varchar(50), conclusion varchar(500), order_no varchar(50),
  FOREIGN KEY(point_code,revision) REFERENCES monitor_rule(point_code,revision),
  FOREIGN KEY(order_no) REFERENCES work_order(no)
);
CREATE INDEX monitor_by_point ON monitor_alarm(point_code,id);
CREATE TABLE monitor_gap (
  point_code varchar(40) NOT NULL, since_ms bigint NOT NULL, resumed_ms bigint NOT NULL,
  PRIMARY KEY(point_code,since_ms), FOREIGN KEY(point_code) REFERENCES monitor_point(code)
);
