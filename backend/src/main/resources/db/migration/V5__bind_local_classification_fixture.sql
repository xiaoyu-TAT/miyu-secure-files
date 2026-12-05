-- 只保存内置合成样例的枚举名，让上传可复核建议对应的 TXT。正文和候选文件不进入审计表。
ALTER TABLE audit_events
    ADD COLUMN classification_fixture ENUM('PUBLIC_NOTICE', 'INTERNAL_GUIDE', 'CONFIDENTIAL_RECORD', 'RESTRICTED_POLICY');
