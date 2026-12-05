-- 仅对 V1–V6 的密屿业务表追加中文备注。列定义以独立 MySQL 8.4 实例的 SHOW CREATE TABLE 为基线。

ALTER TABLE access_requests
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `file_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联文件的业务标识',
    MODIFY COLUMN `applicant_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '发起权限申请的账号',
    MODIFY COLUMN `requested_view` tinyint(1) NOT NULL DEFAULT '1' COMMENT '申请查看权，1为请求',
    MODIFY COLUMN `requested_download` tinyint(1) NOT NULL COMMENT '申请下载权，1为请求',
    MODIFY COLUMN `reason` varchar(500) NOT NULL COMMENT '申请人提供的业务理由',
    MODIFY COLUMN `status` enum('PENDING','APPROVED','REJECTED') NOT NULL DEFAULT 'PENDING' COMMENT '流程状态：PENDING待处理，APPROVED批准，REJECTED拒绝',
    MODIFY COLUMN `created_at` datetime(6) NOT NULL COMMENT '创建时间，UTC，精度为微秒',
    MODIFY COLUMN `decided_by` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '作出审批决定的账号，待处理时为空',
    MODIFY COLUMN `decided_at` datetime(6) DEFAULT NULL COMMENT '审批决定时间，UTC，精度为微秒',
    MODIFY COLUMN `decision_reason` varchar(500) DEFAULT NULL COMMENT '批准或拒绝的业务说明',
    MODIFY COLUMN `pending_applicant_id` char(36) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (if(((`status` = _utf8mb4'PENDING') and (0 <> `requested_view`)),`applicant_id`,NULL)) STORED COMMENT '待审查看申请的账号生成列，用于并发防重',
    MODIFY COLUMN `pending_download_applicant_id` char(36) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS (if(((`status` = _utf8mb4'PENDING') and (0 <> `requested_download`)),`applicant_id`,NULL)) STORED COMMENT '待审下载申请的账号生成列，用于并发防重',
    COMMENT = '文件查看与下载权限申请';

ALTER TABLE account_roles
    MODIFY COLUMN `account_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联应用账号标识',
    MODIFY COLUMN `role_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联应用角色标识',
    COMMENT = '账号与角色授予关系';

ALTER TABLE account_sessions
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `account_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联应用账号标识',
    MODIFY COLUMN `refresh_token_hash` binary(32) NOT NULL COMMENT '刷新凭证的32字节不可逆摘要，不存原始凭证',
    MODIFY COLUMN `created_at` datetime(6) NOT NULL COMMENT '创建时间，UTC，精度为微秒',
    MODIFY COLUMN `expires_at` datetime(6) NOT NULL COMMENT '有效期截止时间，UTC，精度为微秒',
    MODIFY COLUMN `revoked_at` datetime(6) DEFAULT NULL COMMENT '撤销生效时间，UTC，空值表示未撤销',
    COMMENT = '本机登录会话和刷新凭证摘要';

ALTER TABLE accounts
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `department_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联组织部门标识',
    MODIFY COLUMN `username` varchar(100) NOT NULL COMMENT '登录使用的用户名标识',
    MODIFY COLUMN `display_name` varchar(150) NOT NULL COMMENT '工作台可见账号名称',
    MODIFY COLUMN `email` varchar(254) NOT NULL COMMENT '登录和有权账号检索使用的邮箱',
    MODIFY COLUMN `password_hash` varchar(255) NOT NULL COMMENT '供认证比对的密码哈希，不存明文',
    MODIFY COLUMN `status` enum('ACTIVE','DISABLED','LOCKED') NOT NULL COMMENT 'ACTIVE启用，DISABLED停用，LOCKED锁定',
    MODIFY COLUMN `must_change_password` tinyint(1) NOT NULL DEFAULT '0' COMMENT '是否要求先修改初始口令，1为是',
    MODIFY COLUMN `last_login_at` datetime(6) DEFAULT NULL COMMENT '最近成功登录时间，UTC，尚未登录时为空',
    COMMENT = '应用账号与状态';

ALTER TABLE audit_events
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `request_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联同一次业务请求的追踪标识',
    MODIFY COLUMN `category` varchar(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '审计分类，例如文件、权限、分享或知识库',
    MODIFY COLUMN `action` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '后端产生的业务动作代码',
    MODIFY COLUMN `outcome` enum('SUCCESS','FAILURE','DENIED') NOT NULL COMMENT 'SUCCESS成功，FAILURE失败，DENIED拒绝',
    MODIFY COLUMN `risk` enum('LOW','MEDIUM','HIGH','CRITICAL') NOT NULL DEFAULT 'LOW' COMMENT 'LOW低，MEDIUM中，HIGH高，CRITICAL严重',
    MODIFY COLUMN `actor_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '执行动作的账号标识，可为空',
    MODIFY COLUMN `target_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '被操作的业务对象标识，可为空',
    MODIFY COLUMN `subject_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '受当前操作影响的主体标识，可为空',
    MODIFY COLUMN `access_request_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '关联权限审批申请标识',
    MODIFY COLUMN `acl_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '关联直接授权记录标识',
    MODIFY COLUMN `share_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '对应受控分享业务标识',
    MODIFY COLUMN `reason_code` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '稳定的业务原因代码，不保存敏感内容',
    MODIFY COLUMN `source_ip` varchar(45) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '连接来源 IP，支持 IPv4 或 IPv6',
    MODIFY COLUMN `permissions` json NOT NULL COMMENT '权限代码数组，VIEW为查看，DOWNLOAD为下载，SHARE为分享',
    MODIFY COLUMN `expires_at` datetime(6) DEFAULT NULL COMMENT '有效期截止时间，UTC，精度为微秒',
    MODIFY COLUMN `occurred_at` datetime(6) NOT NULL COMMENT '审计事件发生时间，UTC，精度为微秒',
    MODIFY COLUMN `classification_status` enum('AVAILABLE','UNAVAILABLE','NOT_REQUESTED') DEFAULT NULL COMMENT '分级建议状态：可用、不可用或未请求',
    MODIFY COLUMN `confirmed_security_level` enum('PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED') DEFAULT NULL COMMENT '上传者最终确认的公开、内部、机密或受限密级',
    MODIFY COLUMN `classification_request_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '可追踪分级建议请求的标识',
    MODIFY COLUMN `classification_fixture` enum('PUBLIC_NOTICE','INTERNAL_GUIDE','CONFIDENTIAL_RECORD','RESTRICTED_POLICY') DEFAULT NULL COMMENT '关联合成演示样本类别，不保存原文',
    MODIFY COLUMN `knowledge_scope` varchar(48) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '问答或管理动作对应的知识库范围标识',
    MODIFY COLUMN `knowledge_sources` json DEFAULT NULL COMMENT '审计可见的文件或资料编号及版本编号数组，不含原内容',
    COMMENT = '只追加的业务审计事件';

ALTER TABLE departments
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `name` varchar(150) NOT NULL COMMENT '用户可见显示名称',
    COMMENT = '组织部门';

ALTER TABLE file_acl
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `file_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联文件的业务标识',
    MODIFY COLUMN `subject_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '实际获得文件权限的主体账号',
    MODIFY COLUMN `granted_by` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '执行授权决定的账号',
    MODIFY COLUMN `source_access_request_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '如由申请审批授予，记录对应申请标识',
    MODIFY COLUMN `permissions` json NOT NULL COMMENT '权限代码数组，VIEW为查看，DOWNLOAD为下载，SHARE为分享',
    MODIFY COLUMN `created_at` datetime(6) NOT NULL COMMENT '创建时间，UTC，精度为微秒',
    MODIFY COLUMN `expires_at` datetime(6) NOT NULL COMMENT '有效期截止时间，UTC，精度为微秒',
    MODIFY COLUMN `revoked_at` datetime(6) DEFAULT NULL COMMENT '撤销生效时间，UTC，空值表示未撤销',
    COMMENT = '文件直接访问授权';

ALTER TABLE file_entries
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `parent_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '上级目录标识，根级条目为空',
    MODIFY COLUMN `owner_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '文件或目录的所有者账号',
    MODIFY COLUMN `department_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联组织部门标识',
    MODIFY COLUMN `request_applicant_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '可从指定入口申请权限的账号',
    MODIFY COLUMN `current_version_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '当前有效文件版本标识，目录为空',
    MODIFY COLUMN `name` varchar(255) NOT NULL COMMENT '用户可见显示名称',
    MODIFY COLUMN `kind` enum('FILE','FOLDER') NOT NULL COMMENT 'FILE普通文件，FOLDER目录',
    MODIFY COLUMN `security_level` enum('PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED') NOT NULL COMMENT 'PUBLIC公开，INTERNAL内部，CONFIDENTIAL机密，RESTRICTED受限',
    MODIFY COLUMN `state` enum('ACTIVE','TRASHED','PURGED') NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE在用，TRASHED回收，PURGED清除',
    MODIFY COLUMN `created_at` datetime(6) NOT NULL COMMENT '创建时间，UTC，精度为微秒',
    MODIFY COLUMN `updated_at` datetime(6) NOT NULL COMMENT '业务条目最后更新时间，UTC，精度为微秒',
    COMMENT = '文件和目录业务条目';

ALTER TABLE file_share_invitations
    MODIFY COLUMN `share_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '对应受控分享业务标识',
    MODIFY COLUMN `invitee_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '获邀使用该分享的账号',
    MODIFY COLUMN `revoked_at` datetime(6) DEFAULT NULL COMMENT '撤销生效时间，UTC，空值表示未撤销',
    COMMENT = '指定收件人邀请及单独撤销';

ALTER TABLE file_share_sessions
    MODIFY COLUMN `ticket_hash` binary(32) NOT NULL COMMENT '分享消费凭证的32字节摘要，不存原始凭证',
    MODIFY COLUMN `share_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '对应受控分享业务标识',
    MODIFY COLUMN `invitee_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '已兑换分享并绑定票据的收件人账号',
    MODIFY COLUMN `account_session_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '票据绑定的登录会话标识，退出后失效',
    MODIFY COLUMN `expires_at` datetime(6) NOT NULL COMMENT '有效期截止时间，UTC，精度为微秒',
    COMMENT = '已兑换邀请分享访问会话';

ALTER TABLE file_shares
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `file_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联文件的业务标识',
    MODIFY COLUMN `creator_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '创建受控分享的账号',
    MODIFY COLUMN `link_hash` binary(32) NOT NULL COMMENT '分享链接令牌的32字节摘要，不存原始链接',
    MODIFY COLUMN `permission` enum('PREVIEW','DOWNLOAD') NOT NULL COMMENT 'PREVIEW仅查看，DOWNLOAD允许下载',
    MODIFY COLUMN `password_hash` varchar(100) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '可选分享口令哈希，不存明文',
    MODIFY COLUMN `watermark` tinyint(1) NOT NULL COMMENT '是否对预览启用水印，1为启用',
    MODIFY COLUMN `created_at` datetime(6) NOT NULL COMMENT '创建时间，UTC，精度为微秒',
    MODIFY COLUMN `expires_at` datetime(6) NOT NULL COMMENT '有效期截止时间，UTC，精度为微秒',
    MODIFY COLUMN `max_access_count` int unsigned DEFAULT NULL COMMENT '允许兑换的最高次数，空值为不限次',
    MODIFY COLUMN `used_access_count` bigint unsigned NOT NULL DEFAULT '0' COMMENT '已经成功兑换的次数',
    MODIFY COLUMN `revoked_at` datetime(6) DEFAULT NULL COMMENT '撤销生效时间，UTC，空值表示未撤销',
    MODIFY COLUMN `revocation_reason` enum('MANUAL','CREATOR_PERMISSION_LOST') DEFAULT NULL COMMENT 'MANUAL手工撤销，CREATOR_PERMISSION_LOST创建者失权',
    COMMENT = '受控分享及次数策略';

ALTER TABLE file_versions
    MODIFY COLUMN `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    MODIFY COLUMN `file_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联文件的业务标识',
    MODIFY COLUMN `uploaded_by` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '登记当前版本的上传账号',
    MODIFY COLUMN `version_number` int unsigned NOT NULL COMMENT '文件内版本序号，从1开始',
    MODIFY COLUMN `storage_key` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '存在私有存储的加密对象标识，不是公开地址',
    MODIFY COLUMN `media_type` varchar(127) NOT NULL COMMENT '由后端验证的媒体类型',
    MODIFY COLUMN `size_bytes` bigint NOT NULL COMMENT '明文内容长度，单位字节',
    MODIFY COLUMN `sha256` binary(32) NOT NULL COMMENT '用于完整性核对的32字节SHA-256摘要',
    MODIFY COLUMN `cipher_nonce` varbinary(12) DEFAULT NULL COMMENT '加密正文使用的随机数，单位字节',
    MODIFY COLUMN `integrity_status` enum('PENDING','VERIFIED','FAILED') NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING待核验，VERIFIED已验证，FAILED校验失败',
    MODIFY COLUMN `created_at` datetime(6) NOT NULL COMMENT '创建时间，UTC，精度为微秒',
    COMMENT = '文件版本及加密正文元数据';

ALTER TABLE knowledge_demo_members
    MODIFY COLUMN `scope_id` varchar(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '所属知识库范围业务标识',
    MODIFY COLUMN `account_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联应用账号标识',
    COMMENT = '合成报销知识库范围成员';

ALTER TABLE knowledge_demo_scopes
    MODIFY COLUMN `id` varchar(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '记录唯一业务标识',
    COMMENT = '合成知识库范围注册';

ALTER TABLE knowledge_demo_sources
    MODIFY COLUMN `scope_id` varchar(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '所属知识库范围业务标识',
    MODIFY COLUMN `source_code` varchar(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '知识库合成资料的稳定登记编码',
    MODIFY COLUMN `file_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联文件的业务标识',
    MODIFY COLUMN `version_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '对应文件版本的业务标识',
    MODIFY COLUMN `approved_level` enum('PUBLIC','INTERNAL','CONFIDENTIAL','RESTRICTED') NOT NULL COMMENT '登记版本获准使用的文件密级，变化时须重新核对',
    COMMENT = '合成知识库已批准的文件版本';

ALTER TABLE roles
    MODIFY COLUMN `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '用于角色判定和权限分配的固定角色代码',
    MODIFY COLUMN `name` varchar(100) NOT NULL COMMENT '用户可见显示名称',
    COMMENT = '应用角色定义';
