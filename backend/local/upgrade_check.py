"""用独立库验证 V19 存量记录依次经过后续 Flyway 迁移。只保留计数和状态。"""
import json
from pathlib import Path
import shutil
import subprocess
import tempfile

from security_check import BACKEND, BASE, fingerprint, isolated_mysql, load_selected, run


def migrate(build, env, target=None):
    """使用项目自己的 Spring 配置和迁移账号，启动前不连接任何已有实例。"""
    options = ["-Dspring.flyway.target=" + str(target)] if target else []
    run(["mvn", "-o", "-B", "-ntp", *options,
         "-Dtest=MySqlFoundationTests#versionsStorageEngineAndAuditPrivilegesMatchLocalDesign", "test"], build, env)


# 同一用户的两份旧分享不能因新唯一约束互相冲突。旧任务的实测摘要不可套用登记值。
SEED = """
SET @dep=UUID(), @owner=UUID(), @file=UUID(), @ver=UUID(), @ts=UTC_TIMESTAMP(6) - INTERVAL 12 MINUTE;
SET @restored=UUID(), @original=UUID(), @check=UUID();
INSERT INTO departments(id,name) VALUES (@dep,'合成升级部门');
INSERT INTO accounts(id,department_id,username,display_name,email,password_hash,status)
VALUES (@owner,@dep,@owner,'合成升级账号',CONCAT(@owner,'@example.invalid'),'fixture-no-login','ACTIVE');
INSERT INTO file_entries(id,owner_id,department_id,name,kind,security_level,created_at,updated_at)
VALUES (@file,@owner,@dep,'合成升级.txt','FILE','INTERNAL',@ts,@ts + INTERVAL 2 MINUTE),
       (@restored,@owner,@dep,'已恢复的合成文件.txt','FILE','INTERNAL',@ts,@ts + INTERVAL 5 MINUTE);
INSERT INTO file_versions(id,file_id,uploaded_by,version_number,storage_key,media_type,size_bytes,sha256,created_at)
VALUES (@ver,@file,@owner,1,UUID(),'text/plain',1,UNHEX(SHA2('A',256)),@ts),
       (@original,@restored,@owner,1,UUID(),'text/plain',1,UNHEX(SHA2('B',256)),@ts);
UPDATE file_entries SET current_version_id=@ver WHERE id=@file;
UPDATE file_entries SET current_version_id=@original WHERE id=@restored;
INSERT INTO file_shares(id,file_id,creator_id,link_hash,permission,watermark,created_at,expires_at)
VALUES (UUID(),@file,@owner,RANDOM_BYTES(32),'PREVIEW',1,@ts + INTERVAL 3 MINUTE,@ts + INTERVAL 1 HOUR),
       (UUID(),@file,@owner,RANDOM_BYTES(32),'DOWNLOAD',1,@ts + INTERVAL 3 MINUTE,@ts + INTERVAL 1 HOUR);
-- 第一份文件只有任务之前的成功回收和任务之后的失败回收。第二份文件有两轮成功回收、原地恢复。
-- 第二份已完成的旧校验保留原样，只有仍在等待重试的目标任务应在升级时结束。
INSERT INTO integrity_checks(id,file_id,version_id,requested_by,status,attempts,created_at,run_after,finished_at)
VALUES (UUID(),@restored,@original,@owner,'VERIFIED',1,@ts,@ts,@ts),
       (UUID(),@file,@ver,@owner,'PENDING',0,@ts + INTERVAL 3 MINUTE,@ts + INTERVAL 1 DAY,NULL),
       (@check,@restored,@original,@owner,'PENDING',1,@ts + INTERVAL 1 MINUTE,@ts + INTERVAL 1 HOUR,NULL);
INSERT INTO audit_events(id,request_id,category,action,outcome,actor_id,target_id,version_id,permissions,occurred_at)
VALUES (UUID(),UUID(),'FILE','FILE_TRASHED','SUCCESS',@owner,@file,@ver,JSON_ARRAY(),@ts + INTERVAL 1 MINUTE),
       (UUID(),UUID(),'FILE','FILE_RESTORED','SUCCESS',@owner,@file,@ver,JSON_ARRAY(),@ts + INTERVAL 2 MINUTE),
       (UUID(),UUID(),'FILE','FILE_TRASHED','DENIED',@owner,@file,@ver,JSON_ARRAY(),@ts + INTERVAL 4 MINUTE),
       (UUID(),UUID(),'FILE','FILE_TRASHED','SUCCESS',@owner,@restored,@original,JSON_ARRAY(),@ts + INTERVAL 2 MINUTE),
       (UUID(),UUID(),'FILE','FILE_RESTORED','SUCCESS',@owner,@restored,@original,JSON_ARRAY(),@ts + INTERVAL 3 MINUTE),
       (UUID(),UUID(),'FILE','FILE_TRASHED','SUCCESS',@owner,@restored,@original,JSON_ARRAY(),@ts + INTERVAL 4 MINUTE),
       (UUID(),UUID(),'FILE','FILE_RESTORED','SUCCESS',@owner,@restored,@original,JSON_ARRAY(),@ts + INTERVAL 5 MINUTE);
"""


def check(root):
    build, state = root / "build", root / "mysql"
    build.mkdir()
    shutil.copy2(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    with isolated_mysql(state) as (mysql, port):
        env = dict(BASE, MIYU_TEST_MYSQL="true", MIYU_DB_PORT=port,
                   MIYU_FILE_STORAGE_DIRECTORY=str(root / "files"),
                   MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"))
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})

        def query(sql):
            return mysql("mysql", "-NBe", sql).decode().strip()

        version = "SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success=1"
        migrate(build, env, 19)
        if query(version) != "19":
            raise RuntimeError("未建立 V19 基线")
        query(SEED)
        # 仅在隔离进程内对照旧分享的身份、链接校验值、领取计数与期限，结果不输出摘要。
        share_state = """SELECT SHA2(GROUP_CONCAT(CONCAT_WS('|',id,file_id,creator_id,HEX(link_hash),permission,
                used_access_count,created_at,expires_at) ORDER BY id),256) FROM file_shares"""
        before_shares = query(share_state)
        # 现有企业演示环境的起点是 V22。仅在此临时库补一位合成申请人，验证升级不会发出旧交接。
        migrate(build, env, 22)
        if query(version) != "22":
            raise RuntimeError("未建立 V22 存量交接基线")
        query("""
            SET @member=UUID();
            INSERT INTO accounts(id,department_id,username,display_name,email,password_hash,status)
            SELECT @member,department_id,@member,'旧版合成申请人',CONCAT(@member,'@example.invalid'),'fixture-no-login','ACTIVE'
            FROM file_entries WHERE name='合成升级.txt';
            UPDATE file_entries SET request_applicant_id=@member WHERE name='合成升级.txt';
        """)
        legacy_identity = """SELECT CONCAT_WS('|',id,owner_id,request_applicant_id,current_version_id,updated_at)
                             FROM file_entries WHERE name='合成升级.txt' AND request_applicant_id IS NOT NULL"""
        previous = query(legacy_identity)
        migrate(build, env)
        after = int(query(version))
        notices = int(query("SELECT COUNT(*) FROM file_entries WHERE request_notice_pending IS NOT FALSE"))
        if not previous or previous != query(legacy_identity) or notices:
            raise RuntimeError("升级必须保留旧指定申请人与文件版本，且不能给旧文件补发待办")
        shares = int(query("""SELECT COUNT(*) FROM file_shares s JOIN file_entries f ON f.id=s.file_id
                WHERE operation_id IS NULL AND confirmed_version_id IS NULL AND revoked_at IS NULL
                AND f.current_version_id IS NOT NULL AND s.inbox_enabled IS FALSE"""))
        checks = query("""SELECT c.status FROM integrity_checks c JOIN file_entries f ON f.id=c.file_id
                WHERE c.version_id=f.current_version_id AND NOT c.historical AND expected_sha256 IS NULL
                AND actual_sha256 IS NULL AND c.status IN ('PENDING','VERIFIED') ORDER BY c.status""").splitlines()
        # 升级不搬迁密文，不替未分析原件补填结论，也不补发站内邀请、代设保留期或凭空生成审批。
        retained = int(query("""SELECT COUNT(*) FROM file_versions v JOIN file_entries f ON v.id=f.current_version_id
                WHERE v.storage_backend='LOCAL' AND v.saved_level IS NULL AND v.suggested_level IS NULL
                  AND v.level_reasons IS NULL AND v.level_confidence IS NULL AND v.level_model IS NULL
                  AND f.state='ACTIVE' AND f.retention_until IS NULL AND f.archived_at IS NULL"""))
        if retained != 2 or int(query("SELECT COUNT(*) FROM file_reviews")):
            raise RuntimeError("旧资料不应自动迁移密文、生成审批、保留期限或分级推断")
        # 入库时间和旧邀请都不能替代专门的外发或销毁决定。旧文件只能在后续启动时建立本机索引。
        inherited = {table: int(query("SELECT COUNT(*) FROM " + table))
                     for table in ("file_ai_reviews", "destruction_reviews", "destruction_items")}
        if any(inherited.values()) or int(query("SELECT COUNT(*) FROM file_search_state WHERE embedding<>'NONE'")):
            raise RuntimeError("旧数据不得继承云端外发或销毁批准")
        # 过去的当前/历史任务即使之后遇到归档，也没有“主动申请归档复检”的依据。
        inherited_archive = int(query("SELECT COUNT(*) FROM integrity_checks WHERE archive_snapshot IS NOT NULL"))
        reloads = int(query("SELECT COUNT(*) FROM file_search_state WHERE reload_failures<>0 OR reload_after IS NOT NULL"))
        if inherited_archive or reloads or after < 31 or shares != 2 or before_shares != query(share_state) or checks != ["PENDING", "VERIFIED"]:
            raise RuntimeError("升级后的旧分享或校验任务不符合兼容约定")

        # 完成记录须与被回收的原任务同文件、同版本，不能冒用回收人及其请求或伪造实测结果。
        retired = query("""SELECT c.reason_code FROM integrity_checks c JOIN file_entries f ON f.id=c.file_id
                JOIN file_versions v ON v.id=c.version_id AND v.file_id=c.file_id
                WHERE f.state='ACTIVE' AND f.current_version_id=c.version_id AND v.last_checked_at IS NULL
                AND c.status='SUPERSEDED' AND c.attempts=1 AND c.finished_at IS NOT NULL AND c.waiting_version IS NULL
                AND NOT c.historical AND c.expected_sha256 IS NULL AND c.actual_sha256 IS NULL AND c.alert_id IS NULL
                AND (SELECT COUNT(*) FROM audit_events t WHERE t.action='FILE_TRASHED' AND t.outcome='SUCCESS'
                     AND t.target_id=c.file_id AND t.version_id=c.version_id AND t.occurred_at>c.created_at)=2""").splitlines()
        completed = int(query("""SELECT COUNT(*) FROM audit_events e JOIN integrity_checks c ON c.id=e.check_id
                WHERE c.status='SUPERSEDED' AND e.category='FILE' AND e.action='FILE_CHECK_COMPLETED'
                AND e.outcome='SUCCESS' AND e.reason_code=c.reason_code AND e.occurred_at=c.finished_at
                AND e.target_id=c.file_id AND e.version_id=c.version_id AND e.actor_id IS NULL AND e.source_ip IS NULL
                AND e.id<>e.request_id AND NOT EXISTS (SELECT 1 FROM audit_events t
                     WHERE t.action='FILE_TRASHED' AND t.request_id=e.request_id)"""))
        total = int(query("SELECT COUNT(*) FROM audit_events WHERE action='FILE_CHECK_COMPLETED'"))
        if retired != ["FILE_TRASHED"] or completed != 1 or total != 1:
            raise RuntimeError("升级未按回收依据独立终止旧任务或重复写入迁移审计")
    return dict(backendSha256=fingerprint(build), before=19, after=after, preservedShares=shares, legacyChecks=checks,
                preservedApplicant=True, legacyNotices=notices, legacyLocalVersions=retained, legacyInbox=0, inheritedOperations=inherited, inheritedArchiveChecks=inherited_archive, inheritedReloads=reloads,
                retiredChecks=len(retired), completionEvents=completed, retiredReason=retired[0])


if __name__ == "__main__":
    try:
        with tempfile.TemporaryDirectory(prefix="miyu-upgrade-") as folder:
            result = check(Path(folder))
        print(json.dumps(dict(result, cleaned=True)))
    except subprocess.CalledProcessError:
        raise SystemExit("隔离迁移或合成数据核对失败") from None
