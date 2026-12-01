-- Durable mail claim fencing. Existing V1-V7 checksums remain unchanged.
ALTER TABLE mail_delivery ADD COLUMN lease_token CHAR(36) NULL,
  ADD INDEX idx_mail_lease(status,lease_until,id);
