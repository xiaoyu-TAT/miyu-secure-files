#!/usr/bin/env python3
"""本地专项验收入口。仅在一次性 MySQL、私有文件目录和随机 HTTPS 端口上运行。

先执行默认 Maven 测试（包括 MySQL 用例），再单独启动真实 HTTPS 测试。
输出仅包括源码指纹与测试计数。原始报告可能带有环境信息，随临时副本一同回收。
"""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

from recovery.drill import BACKEND, BASE, isolated_mysql, run


def load_selected(env, path, names):
    """只载入当前临时目录生成的指定项。应用和测试进程均不取得数据库 root 密码。"""
    for line in path.read_text().splitlines():
        key, value = line.split("=", 1)
        if key in names:
            env[key] = value
    if not names.issubset(env):
        raise RuntimeError("临时配置不完整")


def fingerprint(build):
    """按相对路径排序，用文件名和内容摘要标记本次源码，排除密钥、构建产物和测试输出。"""
    digest = hashlib.sha256()
    for path in [build / "pom.xml", *sorted((build / "src").rglob("*"))]:
        if path.is_file():
            digest.update(path.relative_to(build).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def verify(build, env, transport=False):
    # 只允许 Maven 本地依赖。单独启动 HTTPS，避免真实握手用例被普通测试环境跳过。
    options = ["-Dtest=SecurityTransportDrill"] if transport else []
    result = subprocess.run(["mvn", "-o", "-B", "-ntp", "-DargLine=-Djava.awt.headless=true", *options, "test"],
                            cwd=build, env=env, capture_output=True, timeout=240)
    counts = [0, 0, 0, 0]
    classes = {}
    for report in (build / "target/surefire-reports").glob("TEST-*.xml"):
        if transport != report.name.endswith(".SecurityTransportDrill.xml"):
            continue
        suite = ET.parse(report).getroot()
        name = suite.attrib["name"].split(".")[-1]
        # 留档只保留测试类名和汇总数，不复制 XML 的环境属性、异常详情或请求内容。
        classes[name] = int(suite.attrib["tests"])
        for i, field in enumerate(("tests", "failures", "errors", "skipped")):
            counts[i] += int(suite.attrib[field])
        for case in suite.findall("testcase"):
            if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
                print("需复查", name, file=sys.stderr)
    required = {"SecurityTransportDrill"} if transport else {
        "ContentSecurityTests", "MySqlFoundationTests", "RolePolicyHttpTests", "WorkflowQueriesTests", "FileWorkflowTests"}
    print("真实 HTTPS" if transport else "后端回归", "共 %d 项，失败 %d，错误 %d，跳过 %d" % tuple(counts), file=sys.stderr)
    if result.returncode or any(not classes.get(name) for name in required) or any(counts[1:]):
        raise RuntimeError("专项验收未通过。请核对本机 Java 21、Maven 离线缓存、测试类及构建状态。")
    return dict(tests=counts[0], failures=counts[1], errors=counts[2], skipped=counts[3], suites=classes)


def check(root):
    build, state, certs = root / "backend", root / "db", root / "https"
    build.mkdir()
    shutil.copy(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    summary = {"backendSha256": fingerprint(build),
               "startedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")}
    print("后端源码 SHA-256", summary["backendSha256"], file=sys.stderr)
    with isolated_mysql(state) as (mysql, port):
        summary["mysql"] = mysql("mysql", "-NBe", "SELECT VERSION()").decode().strip()
        env = dict(BASE, MIYU_TEST_MYSQL="true", MIYU_DB_PORT=port,
                   MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"), MIYU_MULTIPART_DIRECTORY=str(root / "parts"),
                   MIYU_HTTPS_DIRECTORY=str(certs), MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"))
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})
        summary["regression"] = verify(build, env)
        run([BACKEND / "local/https/prepare.sh"], root, env)
        load_selected(env, certs / "runtime.env", {"MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY"})
        load_selected(env, certs / "demo.env", {"MIYU_DEMO_" + role for role in
                                                ("OWNER", "APPLICANT", "ADMIN", "AUDITOR", "SUPERADMIN")})
        env["MIYU_ISOLATED_HTTPS"] = "true"
        summary["https"] = verify(build, env, transport=True)
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", action="store_true", help="全部通过且环境回收后，向标准输出写入脱敏 JSON")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        if sys.platform == "darwin":
            BASE["JAVA_HOME"] = run(["/usr/libexec/java_home", "-v", "21"], "/tmp", BASE).decode().strip()
        with tempfile.TemporaryDirectory(prefix="miyu-security-", dir="/tmp") as directory:
            evidence = check(Path(directory))
        print("本机后端与传输验收通过，临时数据库、正文及证书已回收。", file=sys.stderr)
        if args.json:
            print(json.dumps(evidence, indent=2, sort_keys=True))
    except subprocess.CalledProcessError as error:
        sys.exit(f"准备环境失败，{Path(error.cmd[0]).name} 退出码 {error.returncode}。")
    except (OSError, RuntimeError, subprocess.TimeoutExpired, ET.ParseError) as error:
        sys.exit(f"验收中止，{error}")
