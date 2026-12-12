-- 目录与原始文件版本一同登记。旧报销样本允许保留空目录字段。
ALTER TABLE knowledge_demo_sources
    ADD COLUMN topic_name VARCHAR(100) NULL COMMENT '已登记版本的资料主题',
    ADD COLUMN example_question VARCHAR(180) NULL COMMENT '仅向可读该版本的成员展示的示例问题';
