-- 旧记录未采集创建时的版本与操作号，保留成对的 NULL，不能用当前文件版本倒填。
-- 操作号按创建者去重，撤销后仍占用原操作号。此表不新增任何可用于交付的明文或响应缓存。
ALTER TABLE file_shares
    ADD COLUMN operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        COMMENT '创建者为本次明确提交生成的操作编号，旧记录为空',
    ADD COLUMN confirmed_version_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        COMMENT '创建时经操作者核对并在文件锁内确认的版本，旧记录为空',
    ADD UNIQUE KEY uk_share_creator_operation (creator_id, operation_id),
    ADD CONSTRAINT ck_share_confirmation CHECK ((operation_id IS NULL) = (confirmed_version_id IS NULL)),
    ADD CONSTRAINT fk_share_confirmed_version FOREIGN KEY (file_id, confirmed_version_id)
        REFERENCES file_versions (file_id, id);
