-- 校园公开资料单独登记，普通文件、文件 ACL 和分享入口没有访问这些版本的路径。
CREATE TABLE hutb_kb_control (
    id TINYINT PRIMARY KEY COMMENT '固定锁行编号，用于串行化校园库导入和管理'
) ENGINE=InnoDB COMMENT='校园公开知识库写入协调锁';
INSERT INTO hutb_kb_control VALUES (1);

CREATE TABLE hutb_kb_members (
    account_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '获准访问校园资料的本机账号标识',
    FOREIGN KEY (account_id) REFERENCES accounts (id)
) ENGINE=InnoDB COMMENT='校园公开知识库阅读成员';

CREATE TABLE hutb_kb_documents (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '资料的可追踪业务标识',
    source_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE COMMENT '桌面语料清单中的稳定来源编码',
    current_revision INT NOT NULL COMMENT '指向当前版本的序号，从1开始',
    status ENUM('DRAFT','PUBLISHED','REMOVED') NOT NULL COMMENT 'DRAFT待发布，PUBLISHED纳入检索，REMOVED已移出'
) ENGINE=InnoDB COMMENT='校园资料登记与发布状态';

CREATE TABLE hutb_kb_versions (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT '引用和历史校验使用的版本标识',
    document_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联校园资料标识',
    revision INT NOT NULL COMMENT '同一资料内递增的版本序号',
    digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '规范化语料快照的SHA-256十六进制摘要',
    snapshot JSON NOT NULL COMMENT '改写事实、检索问句与来源核验元数据的不可变快照',
    UNIQUE KEY uk_hutb_document_revision (document_id, revision),
    FOREIGN KEY (document_id) REFERENCES hutb_kb_documents (id)
) ENGINE=InnoDB COMMENT='校园公开资料不可变版本';
