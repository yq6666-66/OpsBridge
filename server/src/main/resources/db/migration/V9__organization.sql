-- Existing accounts retain their current scope until an administrator assigns a post.
CREATE TABLE org_department (
    name varchar(50) PRIMARY KEY
);
INSERT INTO org_department(name) SELECT DISTINCT department FROM staff;

CREATE TABLE org_post (
    id int AUTO_INCREMENT PRIMARY KEY,
    department varchar(50) NOT NULL,
    name varchar(50) NOT NULL,
    role_code varchar(20) NOT NULL,
    site_code varchar(24) NOT NULL,
    area_scope varchar(60) NOT NULL,
    warehouse_scope varchar(8) NOT NULL,
    extra_site varchar(24),
    price_access boolean NOT NULL,
    UNIQUE(department, name),
    FOREIGN KEY (department) REFERENCES org_department(name)
);
ALTER TABLE staff ADD COLUMN post_id int;
ALTER TABLE staff ADD CONSTRAINT fk_staff_post FOREIGN KEY (post_id) REFERENCES org_post(id);
ALTER TABLE inbox ADD COLUMN archived boolean NOT NULL DEFAULT false;
ALTER TABLE operation_log ADD COLUMN original_role varchar(20);
UPDATE operation_log SET original_role=(SELECT s.role_code FROM staff s WHERE s.username=operation_log.actor);
CREATE INDEX inspection_assignment ON inspection_task(assignee,status);
CREATE INDEX order_assignment ON work_order(assignee,status);
