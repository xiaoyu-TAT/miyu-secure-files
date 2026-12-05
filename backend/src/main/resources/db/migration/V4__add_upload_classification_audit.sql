-- 只保留建议状态及最终密级。建议请求号可被一次已完成上传关联，附件草稿不入库。
ALTER TABLE audit_events
    ADD COLUMN classification_status ENUM('AVAILABLE', 'UNAVAILABLE', 'NOT_REQUESTED'),
    ADD COLUMN confirmed_security_level ENUM('PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED'),
    ADD COLUMN classification_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
    ADD UNIQUE KEY uk_audit_classification_request (classification_request_id);
