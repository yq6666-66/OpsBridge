-- Version 1 captures the original fault review rule. Existing amounts remain unchanged.
CREATE TABLE order_policy (
    revision int PRIMARY KEY,
    review_limit decimal(14,2) NOT NULL CHECK(review_limit>0),
    actor varchar(50) NOT NULL,
    note varchar(300) NOT NULL,
    created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
INSERT INTO order_policy(revision,review_limit,actor,note) VALUES(1,1000,'system','初始复审规则');
ALTER TABLE work_order ADD COLUMN policy_version int NOT NULL DEFAULT 1;
ALTER TABLE work_order ADD CONSTRAINT fk_work_policy FOREIGN KEY (policy_version) REFERENCES order_policy(revision);
ALTER TABLE work_order ADD COLUMN last_urged timestamp NULL;

CREATE TABLE order_helper (
    id bigint AUTO_INCREMENT PRIMARY KEY,
    order_id bigint NOT NULL,
    helper varchar(50) NOT NULL,
    invited_by varchar(50) NOT NULL,
    state varchar(20) NOT NULL,
    instruction varchar(500) NOT NULL,
    invited_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    conclusion varchar(500),
    closed_at timestamp NULL,
    FOREIGN KEY (order_id) REFERENCES work_order(id),
    FOREIGN KEY (helper) REFERENCES staff(username)
);
CREATE INDEX helper_assignments ON order_helper(helper,state,order_id);
CREATE INDEX order_helpers ON order_helper(order_id,state);
