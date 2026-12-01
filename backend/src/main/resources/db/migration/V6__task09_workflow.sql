-- TASK09: immutable definitions and submitted bodies; mutable assignments, append-only history.
CREATE TABLE policy_version (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
 definition JSON NOT NULL, created_by BIGINT UNSIGNED NOT NULL, created_at DATETIME(6) NOT NULL,
 published_by BIGINT UNSIGNED NULL, published_at DATETIME(6) NULL,
 FOREIGN KEY(created_by) REFERENCES `user`(id), FOREIGN KEY(published_by) REFERENCES `user`(id)
) ENGINE=InnoDB;
ALTER TABLE system_config ADD CONSTRAINT fk_config_policy FOREIGN KEY(active_policy_id) REFERENCES policy_version(id);
CREATE TABLE flow_instance (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY, application_id BIGINT UNSIGNED NOT NULL UNIQUE,
 policy_version_id BIGINT UNSIGNED NOT NULL, policy_snapshot JSON NOT NULL, form_snapshot JSON NOT NULL,
 timeout_hours INT UNSIGNED NOT NULL, created_at DATETIME(6) NOT NULL,
 FOREIGN KEY(application_id) REFERENCES application(id), FOREIGN KEY(policy_version_id) REFERENCES policy_version(id),
 CHECK(timeout_hours BETWEEN 1 AND 8760)
) ENGINE=InnoDB;
CREATE TABLE instance_node (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY, instance_id BIGINT UNSIGNED NOT NULL,
 order_no INT UNSIGNED NOT NULL, node_key VARCHAR(64) NOT NULL, name VARCHAR(80) NOT NULL, kind VARCHAR(32) NOT NULL,
 approver_id BIGINT UNSIGNED NOT NULL, original_approver_id BIGINT UNSIGNED NOT NULL, approver_snapshot JSON NOT NULL,
 status VARCHAR(16) NOT NULL, assignment_version BIGINT UNSIGNED NOT NULL DEFAULT 1,
 activated_at DATETIME(6) NULL, due_at DATETIME(6) NULL, handled_at DATETIME(6) NULL,
 pending_instance BIGINT UNSIGNED GENERATED ALWAYS AS (CASE WHEN status='PENDING' THEN instance_id ELSE NULL END) STORED,
 UNIQUE KEY uq_node_order(instance_id,order_no), UNIQUE KEY uq_one_pending(pending_instance),
 KEY idx_node_tasks(approver_id,status,activated_at,id), KEY idx_node_due(status,due_at,id),
 FOREIGN KEY(instance_id) REFERENCES flow_instance(id), FOREIGN KEY(approver_id) REFERENCES `user`(id),
 FOREIGN KEY(original_approver_id) REFERENCES `user`(id),
 CHECK(status IN ('WAITING','PENDING','APPROVED','REJECTED','CANCELLED')), CHECK(assignment_version>=1),
 CHECK((status='WAITING' AND activated_at IS NULL AND due_at IS NULL) OR status<>'WAITING'),
 CHECK(status<>'PENDING' OR (activated_at IS NOT NULL AND due_at IS NOT NULL))
) ENGINE=InnoDB;
CREATE TABLE approval_record (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY, application_id BIGINT UNSIGNED NOT NULL,
 node_id BIGINT UNSIGNED NULL, actor_id BIGINT UNSIGNED NOT NULL, action VARCHAR(32) NOT NULL,
 opinion VARCHAR(2000) NOT NULL DEFAULT '', application_version BIGINT UNSIGNED NOT NULL,
 assignment_version BIGINT UNSIGNED NULL, request_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 actor_snapshot JSON NOT NULL, before_values JSON NULL, after_values JSON NULL, created_at DATETIME(6) NOT NULL,
 KEY idx_approval_actor(actor_id,action,created_at,application_id),
 FOREIGN KEY(application_id) REFERENCES application(id), FOREIGN KEY(node_id) REFERENCES instance_node(id),
 FOREIGN KEY(actor_id) REFERENCES `user`(id), CHECK(action IN ('SUBMIT','APPROVE','REJECT','WITHDRAW','REASSIGN'))
) ENGINE=InnoDB;
CREATE TABLE reminder_record (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,node_id BIGINT UNSIGNED NOT NULL,
 assignment_version BIGINT UNSIGNED NOT NULL,trigger_type VARCHAR(32) NOT NULL,created_at DATETIME(6) NOT NULL,
 UNIQUE KEY uq_reminder(node_id,assignment_version,trigger_type), FOREIGN KEY(node_id) REFERENCES instance_node(id)
) ENGINE=InnoDB;
CREATE TABLE purchase (
 application_id BIGINT UNSIGNED NOT NULL PRIMARY KEY, body JSON NOT NULL, selected_quote_id BIGINT UNSIGNED NULL,
 FOREIGN KEY(application_id) REFERENCES application(id)
) ENGINE=InnoDB;
CREATE TABLE purchase_item (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY, application_id BIGINT UNSIGNED NOT NULL,
 line_no INT UNSIGNED NOT NULL, client_key VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
 body JSON NOT NULL, quantity DECIMAL(12,3) NOT NULL, unit_price DECIMAL(14,2) NOT NULL, line_total DECIMAL(14,2) NOT NULL,
 UNIQUE KEY uq_purchase_line(application_id,line_no), UNIQUE KEY uq_purchase_key(application_id,client_key),
 UNIQUE KEY uq_purchase_item_owner(application_id,id), FOREIGN KEY(application_id) REFERENCES purchase(application_id),
 CHECK(quantity>0),CHECK(unit_price>0),CHECK(line_total BETWEEN 0 AND 10000000)
) ENGINE=InnoDB;
CREATE TABLE supplier_quote (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,application_id BIGINT UNSIGNED NOT NULL,
 line_no INT UNSIGNED NOT NULL,client_key VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
 body JSON NOT NULL,total DECIMAL(14,2) NOT NULL,UNIQUE KEY uq_quote_line(application_id,line_no),
 UNIQUE KEY uq_quote_key(application_id,client_key),UNIQUE KEY uq_quote_owner(application_id,id),
 FOREIGN KEY(application_id) REFERENCES purchase(application_id),CHECK(total>0 AND total<=10000000)
) ENGINE=InnoDB;
ALTER TABLE purchase ADD CONSTRAINT fk_selected_quote FOREIGN KEY(application_id,selected_quote_id) REFERENCES supplier_quote(application_id,id);
CREATE TABLE travel (
 application_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,body JSON NOT NULL,natural_days INT UNSIGNED NOT NULL,
 FOREIGN KEY(application_id) REFERENCES application(id),CHECK(natural_days>=1)
) ENGINE=InnoDB;
CREATE TABLE reimbursement (
 application_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,body JSON NOT NULL,related_application_id BIGINT UNSIGNED NULL,
 FOREIGN KEY(application_id) REFERENCES application(id),FOREIGN KEY(related_application_id) REFERENCES application(id)
) ENGINE=InnoDB;
CREATE TABLE expense_item (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,application_id BIGINT UNSIGNED NOT NULL,
 line_no INT UNSIGNED NOT NULL,client_key VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
 body JSON NOT NULL,amount DECIMAL(14,2) NOT NULL,expense_date DATE NOT NULL,type VARCHAR(32) NOT NULL,
 UNIQUE KEY uq_expense_line(application_id,line_no),UNIQUE KEY uq_expense_key(application_id,client_key),
 UNIQUE KEY uq_expense_owner(application_id,id),FOREIGN KEY(application_id) REFERENCES reimbursement(application_id),
 CHECK(amount>0 AND amount<=10000000)
) ENGINE=InnoDB;
ALTER TABLE file_binding ADD CONSTRAINT fk_binding_expense FOREIGN KEY(application_id,expense_item_id) REFERENCES expense_item(application_id,id),
 ADD CONSTRAINT fk_binding_quote FOREIGN KEY(application_id,quote_id) REFERENCES supplier_quote(application_id,id);
GRANT SELECT,INSERT ON `${flyway:database}`.policy_version TO 'approval_app'@'%';
GRANT UPDATE(published_by,published_at) ON `${flyway:database}`.policy_version TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.flow_instance TO 'approval_app'@'%';
GRANT SELECT,INSERT,UPDATE ON `${flyway:database}`.instance_node TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.approval_record TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.reminder_record TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.purchase TO 'approval_app'@'%';
GRANT UPDATE(selected_quote_id) ON `${flyway:database}`.purchase TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.purchase_item TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.supplier_quote TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.travel TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.reimbursement TO 'approval_app'@'%';
GRANT SELECT,INSERT ON `${flyway:database}`.expense_item TO 'approval_app'@'%';
GRANT UPDATE ON `${flyway:database}`.file_binding TO 'approval_app'@'%';
