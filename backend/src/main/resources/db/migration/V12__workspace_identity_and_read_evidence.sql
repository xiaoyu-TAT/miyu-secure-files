-- 成员号用于在组织内区分同名成员，和不可公开的联系方式、凭证无关。
-- 在已有表上由 MySQL 为既有账号分配唯一序号，后续由唯一约束和自增列维护。
ALTER TABLE accounts
    ADD COLUMN member_number BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '企业内唯一的公开核对号',
    ADD CONSTRAINT uq_member_number UNIQUE (member_number);

-- 一个读取请求只写一行主事件。查看与下载可来自两笔审批，不能靠事后重算推测当时凭据。
-- 老记录不回填，旧 FILE_VIEW 保留“详情或预览”的含义。
ALTER TABLE audit_events
    ADD COLUMN version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '实际业务版本编号',
    ADD COLUMN preview_page INT UNSIGNED COMMENT '返回的 PDF 页码',
    ADD COLUMN view_acl_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '本次读取使用的查看授权',
    ADD COLUMN view_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin COMMENT '查看授权来源申请',
    ADD KEY ix_audit_view_acl (view_acl_id, occurred_at),
    ADD KEY ix_audit_view_request (view_request_id, occurred_at),
    ADD KEY ix_audit_version (version_id, occurred_at);
