CREATE TABLE alarm_pair (
 first_point varchar(40) PRIMARY KEY,
 second_point varchar(40) NOT NULL,
 owner_name varchar(50) NOT NULL,
 enabled boolean NOT NULL,
 revision int NOT NULL,
 FOREIGN KEY(first_point) REFERENCES monitor_point(code),
 FOREIGN KEY(second_point) REFERENCES monitor_point(code),
 CHECK(first_point<>second_point)
);
CREATE TABLE alarm_pair_run (
 first_alarm bigint PRIMARY KEY, second_alarm bigint NOT NULL,
 owner_name varchar(50) NOT NULL, revision int NOT NULL,
 order_no varchar(50) NOT NULL, created_at timestamp DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(first_alarm) REFERENCES monitor_alarm(id),
 FOREIGN KEY(second_alarm) REFERENCES monitor_alarm(id),
 FOREIGN KEY(order_no) REFERENCES work_order(no)
);
