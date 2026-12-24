CREATE TABLE deployment_issue (
    id bigint AUTO_INCREMENT PRIMARY KEY,
    site_code varchar(24) NOT NULL,
    problem varchar(500) NOT NULL,
    owner varchar(50) NOT NULL,
    reporter varchar(50) NOT NULL,
    state varchar(16) NOT NULL DEFAULT '待处理',
    version int NOT NULL DEFAULT 1,
    created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX site_state(site_code,state,id),
    FOREIGN KEY(owner) REFERENCES staff(username),
    FOREIGN KEY(reporter) REFERENCES staff(username)
);

CREATE TABLE deployment_issue_event (
    issue_id bigint NOT NULL,
    version int NOT NULL,
    state varchar(16) NOT NULL,
    evidence varchar(500) NOT NULL,
    actor varchar(50) NOT NULL,
    created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(issue_id,version),
    FOREIGN KEY(issue_id) REFERENCES deployment_issue(id)
);
