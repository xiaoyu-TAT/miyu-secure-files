-- 既有申请都含查看权。保留原数据，将待审唯一性细化为文件、账号与单项权限。
ALTER TABLE access_requests
    ADD COLUMN requested_view BOOLEAN NOT NULL DEFAULT TRUE AFTER applicant_id,
    MODIFY COLUMN pending_applicant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(status = 'PENDING' AND requested_view, applicant_id, NULL)) STORED,
    ADD COLUMN pending_download_applicant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (IF(status = 'PENDING' AND requested_download, applicant_id, NULL)) STORED,
    ADD CONSTRAINT uq_access_request_pending_download UNIQUE (file_id, pending_download_applicant_id),
    ADD CONSTRAINT ck_access_request_permission CHECK (requested_view OR requested_download);
