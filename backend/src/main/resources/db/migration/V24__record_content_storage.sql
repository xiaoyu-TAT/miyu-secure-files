-- 文件换版和从历史恢复都登记独立原件，同一文件可以同时保留两种来源。
-- 存量行使用原本的本机目录。升级不搬迁正文、不改存储编号、密钥、随机数或摘要。
ALTER TABLE file_versions
    ADD COLUMN storage_backend VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'LOCAL'
        COMMENT '密文所在位置。LOCAL 为私有目录，MINIO 为本机私有对象桶',
    ADD CONSTRAINT ck_file_storage_backend CHECK (storage_backend IN ('LOCAL', 'MINIO'));
