-- 申请历史完整留存。撤回和被其他流程关闭都不得冒用审批人身份，待审唯一键自动释放。
ALTER TABLE access_requests DROP CHECK ck_request_decision;
ALTER TABLE access_requests
    MODIFY COLUMN status ENUM('PENDING','APPROVED','REJECTED','WITHDRAWN','CLOSED')
        NOT NULL DEFAULT 'PENDING' COMMENT '待审、批准、驳回、撤回、业务关闭',
    ADD CONSTRAINT ck_request_decision CHECK (
        (status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL AND decision_reason IS NULL)
        OR (status = 'APPROVED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)
        OR (status = 'REJECTED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL
            AND decision_reason IS NOT NULL AND CHAR_LENGTH(TRIM(decision_reason)) > 0)
        OR (status IN ('WITHDRAWN','CLOSED') AND decided_by IS NULL AND decided_at IS NOT NULL
            AND decision_reason IS NOT NULL AND CHAR_LENGTH(TRIM(decision_reason)) > 0)
    );
