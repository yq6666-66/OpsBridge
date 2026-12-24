CREATE TABLE knowledge_manual (
    id bigint AUTO_INCREMENT PRIMARY KEY,
    site_code varchar(24) NOT NULL,
    area varchar(60) NOT NULL,
    manual_code varchar(40) NOT NULL,
    title varchar(120) NOT NULL,
    audience varchar(20) NOT NULL,
    latest int NOT NULL,
    enabled boolean NOT NULL,
    changed_by varchar(50) NOT NULL,
    changed_at timestamp(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE(site_code,manual_code),
    INDEX scope_active(site_code,area,enabled)
);
CREATE TABLE knowledge_revision (
    manual_id bigint NOT NULL,
    revision int NOT NULL,
    title varchar(120) NOT NULL,
    audience varchar(20) NOT NULL,
    keywords varchar(300) NOT NULL,
    section_name varchar(80) NOT NULL,
    content mediumtext NOT NULL,
    author varchar(50) NOT NULL,
    created_at timestamp(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(manual_id,revision),
    FOREIGN KEY(manual_id) REFERENCES knowledge_manual(id)
);
