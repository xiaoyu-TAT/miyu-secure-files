#!/usr/bin/env python3
"""在全新 MySQL、临时 MinIO 和独立构建副本验证混合存储。只输出方法名、计数和本轮指纹。"""

import base64
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from minio_runtime import executable, initialize, isolated_env, provision, server
from security_check import BASE, BACKEND, fingerprint, isolated_mysql, load_selected, read_suite


def stage(build, env, method):
    """每阶段新启一个 JVM。用本轮 Surefire 单项成功报告核对命令结果，不用上轮报告充数。"""
    report = build / "target/surefire-reports/TEST-com.miyu.backend.storage.MinioStorageDrill.xml"
    report.unlink(missing_ok=True)
    print(f"正在验证 {method}", file=sys.stderr, flush=True)
    result = subprocess.run(["mvn", "-o", "-B", "-ntp", "-DargLine=-Djava.awt.headless=true",
                             "-Dtest=MinioStorageDrill#" + method, "test"], cwd=build, env=env,
                            capture_output=True, timeout=300)
    if result.returncode:
        # SDK 错误可能包含完整请求与响应头。只取异常类型和 Java 文件行号，不输出原始诊断。
        lines = result.stdout.decode(errors="replace")
        positions = re.findall(r"\b([A-Za-z0-9]+\.java):(?:\[)?(\d+)", lines)
        causes = re.findall(r"Caused by: ([A-Za-z0-9.$]+(?:Error|Exception))", lines)
        raise RuntimeError(f"{method} 未通过，异常类型 {causes[-3:]}，源码位置 {list(dict.fromkeys(positions))[:6]}")
    expected = {"MinioStorageDrill." + method: 1}
    if read_suite(report, False) != ("MinioStorageDrill", 1, expected):
        raise RuntimeError(f"{method} 的执行记录不符")
    return expected


def check(root):
    binary = executable("MIYU_MINIO_BINARY", "minio")
    executable("MIYU_MC_BINARY", "mc")
    version = subprocess.run([binary, "--version"], env={"HOME": str(root)}, capture_output=True, check=True, timeout=10)
    release = re.search(rb"minio version (RELEASE\.\d{4}-\d\d-\d\dT\d\d-\d\d-\d\dZ)", version.stdout)
    build, state, store = root / "build", root / "db", root / "store"
    build.mkdir()
    shutil.copy2(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    digest = fingerprint(build)
    methods = {}
    # 检查环境不接受已存在的端点、桶、凭据和数据库目录，也不会载入日常演示配置。
    with socket.socket() as port:
        port.bind(("127.0.0.1", 0))
        settings = initialize(store, port.getsockname()[1])
    with isolated_mysql(state) as (mysql, mysql_port):
        env = dict(BASE, MIYU_DB_PORT=mysql_port, MIYU_MINIO_DRILL="isolated", MIYU_STORAGE_PROVIDER="local",
                   MIYU_FILE_STORAGE_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
                   MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"), MIYU_MULTIPART_DIRECTORY=str(root / "parts"),
                   MIYU_HTTPS_DIRECTORY=str(root / "https"), MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"),
                   MIYU_HUTB_CORPUS_ROOT=str(root / "empty"), MIYU_HUTB_FACULTY_INDEX=str(root / "unused.tsv"))
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})
        methods.update(stage(build, env, "seedLocalVersion"))
        with server(store, settings):
            env.update(provision(store, settings))
            methods.update(stage(build, env, "writePrivateVersionsAndRollback"))
        # 上一进程已终止。保持端口被占用但不监听，防止停机检查访问无关监听者。
        failures = []
        with socket.socket() as stopped:
            stopped.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            stopped.bind(("127.0.0.1", settings["port"]))
            try:
                methods.update(stage(build, env, "reportOutageWithoutFallback"))
            except RuntimeError as error:
                # 仍可独立检查原件是否保留和修复。任何一项失败都不能生成通过回执。
                failures.append(str(error))
        with server(store, settings):
            try:
                methods.update(stage(build, env, "verifyRestartMissingDamageAndRepair"))
                # 只对本轮刚初始化的临时桶启用对象版本管理。管理凭据不交给应用或测试 JVM。
                management = dict(isolated_env(store), MC_UPDATE="off", MC_DISABLE_PAGER="1",
                                  MC_HOST_miyu=f"http://{settings['user']}:{settings['password']}@127.0.0.1:{settings['port']}")
                subprocess.run([executable("MIYU_MC_BINARY", "mc"), "--json", "version", "enable",
                                "miyu/" + settings["bucket"]], env=management, cwd=store,
                               capture_output=True, check=True, timeout=30)
                methods.update(stage(build, env, "verifyApprovedMixedDestruction"))
            except RuntimeError as error:
                failures.append(str(error))
        if failures:
            raise RuntimeError("\n".join(failures))
        rows = mysql("mysql", "-NBe", """
            SELECT storage_backend, COUNT(*) FROM file_versions GROUP BY storage_backend ORDER BY storage_backend
            """).decode().splitlines()
        if rows != ["LOCAL\t1", "MINIO\t3"]:
            raise RuntimeError("各来源版本数与成功提交数不符")
        cleanup = mysql("mysql", "-NBe", """
            SELECT d.status,f.state,d.version_count,COUNT(i.cleared_at)
            FROM destruction_reviews d JOIN file_entries f ON f.id=d.file_id
            JOIN destruction_items i ON i.review_id=d.id GROUP BY d.id,f.state
            """).decode().splitlines()
        if cleanup != ["COMPLETED\tPURGED\t3\t3"]:
            raise RuntimeError("已批准的混合存储清单未逐版核对")
    if fingerprint(BACKEND) != digest or fingerprint(build) != digest:
        raise RuntimeError("验收期间输入发生变化，请从最终副本重新运行")
    return dict(status="passed", backendSha256=digest, methods=methods, localVersions=1, minioVersions=3, clearedVersions=3,
                serverRelease=release[1].decode() if release else "custom")


if __name__ == "__main__":
    os.umask(0o077)
    try:
        with tempfile.TemporaryDirectory(prefix="miyu-minio-") as directory:
            summary = check(Path(directory))
        print(json.dumps(summary, ensure_ascii=False))
    except RuntimeError as error:
        sys.exit(str(error))
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        sys.exit(f"本机对象存储专项未完成，请核对工具和隔离环境（{type(error).__name__}）")
