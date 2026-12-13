#!/usr/bin/env python3
"""在两套用完即删的本机 MySQL 中完成备份与恢复，不接受已有实例、文件目录或凭据。"""

import base64
import contextlib
import hashlib
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile


BACKEND = Path(__file__).resolve().parents[2]
MYSQL = BACKEND / "local/mysql"
# 不继承终端的数据库、存储、Spring 或 Compose 覆盖项。仅允许本机 Docker 默认上下文。
BASE = {name: os.environ[name] for name in ("PATH", "HOME", "LANG", "JAVA_HOME") if name in os.environ}


def run(args, cwd, env, data=None):
    """命令输出可能包含合成库导出或构建诊断。只把结果交给调用者，不向终端转发原文。"""
    return subprocess.run(args, cwd=cwd, env=env, input=data, capture_output=True, check=True).stdout


@contextlib.contextmanager
def isolated_mysql(state):
    """每个阶段使用不同的卷、凭据和回环端口。清理时只指向本次随机项目。"""
    project = "miyu-recovery-" + secrets.token_hex(12)
    env = dict(BASE, MIYU_COMPOSE_PROJECT=project, MIYU_LOCAL_STATE_DIRECTORY=str(state), MIYU_DB_PORT="0")
    state.mkdir()
    credentials = state / "mysql.env"
    compose = ["docker", "compose", "--project-name", project, "--env-file", credentials, "-f", MYSQL / "compose.yaml"]
    try:
        run([MYSQL / "up.sh"], state, env)
        address = run([*compose, "port", "mysql", "3306"], state, env).decode().strip()
        host, port = address.rsplit(":", 1)
        if host != "127.0.0.1" or not 0 < int(port) <= 65535:
            raise RuntimeError("临时数据库未映射到本机动态端口")

        def mysql(client, *args, data=None):
            # 仅使用容器内临时迁移账号，口令不进入命令行参数。固定模板通过位置参数传递客户端和选项。
            return run([*compose, "exec", "-T", "mysql", "sh", "-c",
                        'export MYSQL_PWD="$MIYU_DB_MIGRATION_PASSWORD"; exec "$@"', "drill",
                        client, "--protocol=TCP", "--host=127.0.0.1", "--ssl-mode=REQUIRED",
                        "--user=miyu_migration", *args, "miyu"], state, env, data)

        if not mysql("mysql", "-NBe", "SELECT VERSION()").startswith(b"8.4."):
            raise RuntimeError("演练需要 MySQL 8.4")
        yield mysql, port
    finally:
        if credentials.exists():
            try:
                run([*compose, "down", "--volumes"], state, env)
            except subprocess.CalledProcessError as error:
                raise RuntimeError(f"临时项目 {project} 清理失败，请核对本机 Docker 状态") from error


def business_check(build, state, port, phase, key):
    """测试只获得一次性应用、迁移凭据和独立传入的正文密钥。每次启动新的 Spring 上下文。"""
    env = dict(BASE, MIYU_DB_PORT=port, MIYU_RECOVERY_STEP=phase, MIYU_FILE_STORAGE_KEY=key,
               MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"))
    for line in (state / "mysql.env").read_text().splitlines():
        name, value = line.split("=", 1)
        if name in ("MIYU_DB_APP_PASSWORD", "MIYU_DB_MIGRATION_PASSWORD"):
            env[name] = value
    run(["mvn", "-o", "-B", "-ntp", "-Dtest=LocalRecoveryDrill", "test"], build, env)


# 从演练实例获取可复核的数据库导出字节，供加密和恢复比对。
def dump(mysql):
    # 停写后按主键顺序导出，以便逐字节比较。禁止 DROP 与表锁，二进制摘要和 nonce 按十六进制保存。
    return mysql("mysqldump", "--single-transaction", "--set-gtid-purged=OFF", "--no-tablespaces",
                 "--skip-triggers", "--skip-add-drop-table", "--skip-add-locks", "--skip-disable-keys",
                 "--skip-comments", "--order-by-primary", "--hex-blob")


def snapshot_cipher(root, mode, key, data):
    """使用 JDK 21 标准库。命令行仅传操作名，SQL 密钥和数据通过匿名管道传递。"""
    java = Path(BASE["JAVA_HOME"]) / "bin/java" if BASE.get("JAVA_HOME") else "java"
    return run([java, Path(__file__).resolve().with_name("SnapshotCipher.java"), mode], root, BASE, key + data)


def restore_sql(root, mysql, key, encrypted, digest):
    """解密进程必须完整通过认证，才允许创建导入进程。"""
    sql = snapshot_cipher(root, "open", key, encrypted)
    if hashlib.sha256(sql).digest() != digest:
        raise RuntimeError("解密所得快照摘要与源库不一致")
    mysql("mysql", data=sql)
    return sql


def reject_corrupt_snapshot(root, mysql, key, encrypted, digest):
    """破坏副本的第一个密文字节，验证真实恢复入口未输出 SQL、新库仍为空。"""
    damaged = bytearray(encrypted)
    damaged[12] ^= 1
    try:
        restore_sql(root, mysql, key, damaged, digest)
    except subprocess.CalledProcessError as error:
        if error.cmd[-1] != "open" or error.returncode != 3 or error.stdout:
            raise
    else:
        raise RuntimeError("损坏的 SQL 快照未被拒绝")
    if mysql("mysql", "-NBe", "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()").strip() != b"0":
        raise RuntimeError("损坏快照校验后目标库已出现表")
    print("损坏的 SQL 快照认证失败，未输出 SQL，目标库仍为空。", flush=True)


# 按文件名建立密文的摘要表，校验恢复后是否缺失、替换或多出文件。
def objects(directory):
    return {path.name: hashlib.sha256(path.read_bytes()).digest() for path in directory.iterdir()}


def counts(mysql):
    """分别统计文件、版本、申请、有效 ACL、已撤销 ACL 和审计事件。"""
    return mysql("mysql", "-NBe", """
        SELECT (SELECT COUNT(*) FROM file_entries), (SELECT COUNT(*) FROM file_versions),
               (SELECT COUNT(*) FROM access_requests),
               (SELECT COUNT(*) FROM file_acl WHERE revoked_at IS NULL AND expires_at > UTC_TIMESTAMP(6)),
               (SELECT COUNT(*) FROM file_acl WHERE revoked_at IS NOT NULL),
               (SELECT COUNT(*) FROM audit_events)
        """).decode().split()


# 在不同的临时实例中分别准备、加密、还原和复核，检查原件可读且已撤销的授权仍被拒绝。
def drill(root):
    # 在临时副本构建，避开原项目的 .local、构建结果和正在运行的工作台。
    build, backup, source, target = (root / name for name in ("build", "backup", "source", "target"))
    build.mkdir()
    shutil.copy(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    backup.mkdir()
    # 正文密钥仅经进程环境交给两次业务验证。SQL 密钥独立生成，只经内存和私有管道传递。
    key = base64.b64encode(secrets.token_bytes(32)).decode()
    sql_key = secrets.token_bytes(32)
    archive = backup / "miyu.sql.gcm"
    print("正在创建源库和合成授权记录。", flush=True)
    with isolated_mysql(source) as (mysql, port):
        business_check(build, source, port, "seed", key)
        before = counts(mysql)
        original = objects(source / "files")
        if before != ["1", "1", "2", "1", "1", "10"] or len(original) != 1:
            raise RuntimeError("源库或密文基线不符")
        sql = dump(mysql)
        digest = hashlib.sha256(sql).digest()
        archive.write_bytes(snapshot_cipher(root, "seal", sql_key, sql))
        del sql
        shutil.copytree(source / "files", backup / "files")
    shutil.rmtree(source)

    print("源实例已回收。正在向新建空库和新目录恢复。", flush=True)
    with isolated_mysql(target) as (mysql, port):
        encrypted = archive.read_bytes()
        reject_corrupt_snapshot(root, mysql, sql_key, encrypted, digest)
        if objects(backup / "files") != original:
            raise RuntimeError("备份的文件对象与原始记录不一致")
        snapshot = restore_sql(root, mysql, sql_key, encrypted, digest)
        shutil.copytree(backup / "files", target / "files", dirs_exist_ok=True)
        if dump(mysql) != snapshot or counts(mysql) != before or objects(target / "files") != original:
            raise RuntimeError("恢复后的逻辑导出、关键表计数或密文校验不一致")
        business_check(build, target, port, "verify", key)
        if counts(mysql) != before[:-1] + ["13"]:
            raise RuntimeError("恢复后的审计追加或授权状态不符")
    print("数据库与密文一致。文件 1、版本 1、申请 2、有效授权 1、已撤销授权 1、审计 10 → 13。")
    print("所有者下载和申请人查看成功，申请人下载仍按 403 ACL_REVOKED 拒绝。")


if __name__ == "__main__":
    os.umask(0o077)
    try:
        if sys.platform == "darwin":
            BASE["JAVA_HOME"] = run(["/usr/libexec/java_home", "-v", "21"], "/tmp", BASE).decode().strip()
        with tempfile.TemporaryDirectory(prefix="miyu-recovery-", dir="/tmp") as directory:
            drill(Path(directory))
        print("恢复演练通过，临时实例和文件已回收。")
    except subprocess.CalledProcessError as error:
        sys.exit(f"演练未通过，{Path(error.cmd[0]).name} 退出码 {error.returncode}。请检查本机依赖与离线缓存。")
    except (OSError, RuntimeError) as error:
        sys.exit(f"演练未通过，{error}")
