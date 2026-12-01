-- Published definitions are append-only; drafts and applicability are separate mutable metadata.
CREATE TABLE flow_template (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 code VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
 name VARCHAR(80) NOT NULL,
 description VARCHAR(2000) NOT NULL DEFAULT '',
 enabled BOOLEAN NOT NULL DEFAULT FALSE,
 current_version_id BIGINT UNSIGNED NULL,
 draft_definition JSON NOT NULL,
 row_version BIGINT UNSIGNED NOT NULL DEFAULT 1,
 created_at DATETIME(6) NOT NULL,
 updated_at DATETIME(6) NOT NULL,
 PRIMARY KEY(id), UNIQUE KEY uq_flow_template_code(code),
 CONSTRAINT ck_flow_template_version CHECK(row_version>=1),
 CONSTRAINT ck_flow_template_enabled CHECK(enabled=0 OR current_version_id IS NOT NULL)
) ENGINE=InnoDB;
CREATE TABLE template_department (
 template_id BIGINT UNSIGNED NOT NULL,
 department_id BIGINT UNSIGNED NOT NULL,
 PRIMARY KEY(template_id,department_id),
 CONSTRAINT fk_template_department_template FOREIGN KEY(template_id) REFERENCES flow_template(id) ON DELETE RESTRICT,
 CONSTRAINT fk_template_department_department FOREIGN KEY(department_id) REFERENCES department(id) ON DELETE RESTRICT
) ENGINE=InnoDB;
CREATE TABLE template_version (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 template_id BIGINT UNSIGNED NOT NULL,
 version_no BIGINT UNSIGNED NOT NULL,
 schema_version INT UNSIGNED NOT NULL,
 definition JSON NOT NULL,
 published_by BIGINT UNSIGNED NOT NULL,
 published_at DATETIME(6) NOT NULL,
 PRIMARY KEY(id), UNIQUE KEY uq_template_version_no(template_id,version_no), UNIQUE KEY uq_template_version_owner(template_id,id),
 CONSTRAINT fk_template_version_template FOREIGN KEY(template_id) REFERENCES flow_template(id) ON DELETE RESTRICT,
 CONSTRAINT fk_template_version_publisher FOREIGN KEY(published_by) REFERENCES `user`(id) ON DELETE RESTRICT,
 CONSTRAINT ck_template_schema_version CHECK(schema_version>=1),
 CONSTRAINT ck_template_version_no CHECK(version_no>=1)
) ENGINE=InnoDB;
ALTER TABLE flow_template ADD CONSTRAINT fk_template_current_version FOREIGN KEY(id,current_version_id) REFERENCES template_version(template_id,id) ON DELETE RESTRICT;
ALTER TABLE application ADD UNIQUE KEY uq_application_template_version(id,template_version_id);
CREATE TABLE custom_form (
 application_id BIGINT UNSIGNED NOT NULL,
 template_version_id BIGINT UNSIGNED NOT NULL,
 form_values JSON NOT NULL,
 PRIMARY KEY(application_id),
 CONSTRAINT fk_custom_form_application FOREIGN KEY(application_id,template_version_id) REFERENCES application(id,template_version_id) ON DELETE RESTRICT,
 CONSTRAINT fk_custom_form_template_version FOREIGN KEY(template_version_id) REFERENCES template_version(id) ON DELETE RESTRICT
) ENGINE=InnoDB;
GRANT SELECT,INSERT,UPDATE ON `${flyway:database}`.flow_template TO 'approval_app'@'%';
GRANT SELECT,INSERT,DELETE ON `${flyway:database}`.template_department TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.template_version TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.custom_form TO 'approval_app'@'%';
