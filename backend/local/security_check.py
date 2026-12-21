#!/usr/bin/env python3
"""本地专项验收入口。仅在一次性 MySQL、私有文件目录和随机 HTTPS 端口上运行。

先执行默认 Maven 测试（包括 MySQL 用例），再单独启动真实 HTTPS 测试。
输出只含源码指纹、计数、测试耗时和合成样例的枚举结果。原始报告可能带有环境信息，随临时副本一同回收。
"""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
import uuid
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


def stage_classifier(root):
    """只复制固定的合成样例模型及本机执行器，供服务端与浏览器测试共用。

    root 为本轮临时目录。调用者负责回收，模型缺失会明确中止，避免落回固定模拟。
    """
    src = BACKEND / ".local/classification/miyu-zh-v1"
    dst = root / "model" / src.name
    if not (src / "miyu-classifier").is_file() or not (src / "model.mlmodelc").is_dir():
        raise RuntimeError("本机分类器尚未准备，未执行真实模型验证")
    dst.mkdir(parents=True)
    shutil.copy2(src / "miyu-classifier", dst)
    shutil.copytree(src / "model.mlmodelc", dst / "model.mlmodelc")
    return dst


def fingerprint(build):
    """按相对路径排序，用文件名和内容摘要标记本次源码，排除密钥、构建产物和测试输出。"""
    digest = hashlib.sha256()
    for path in [build / "pom.xml", *sorted((build / "src").rglob("*"))]:
        # Finder 会在浏览过的目录中生成布局或资源分叉文件。与仓库忽略规则一致，
        # 只排除这两类系统元数据，其余源文件、资源、迁移及测试仍全部计入。
        if path.is_file() and path.name != ".DS_Store" and not path.name.startswith("._"):
            digest.update(path.relative_to(build).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def revocation_timings(output):
    """仅接收整数组成的合成计时行。缺一组、重复轮次或读取次数不符均不生成证据。"""
    groups = []
    samples = [tuple(map(int, line.split()[1:])) for line in output.splitlines()
               if re.fullmatch(rb"MIYU_REVOKE(?: [0-9]+){12}", line)]
    if len(samples) != 20:
        raise RuntimeError("撤权计时记录不完整")
    labels = ("serviceNs", "innodbRowWaitMs", "lockQueryNs", "separateReads", "sharedReads",
              "separateHistoryNs", "sharedHistoryNs", "separateScanNs", "sharedScanNs")
    for rows in (16, 128):
        for shares in (1, 12):
            batch = [s for s in samples if s[:2] == (rows, shares)]
            if sorted(s[2] for s in batch) != list(range(1, 6)) or any(s[6:8] != (shares, 1) for s in batch):
                raise RuntimeError("撤权对照轮次或查询次数与预期不符")
            medians = {key: statistics.median(values) for key, values in zip(labels, zip(*(s[3:] for s in batch)))}
            groups.append(dict(historyRows=rows, activeShares=shares, samples=len(batch),
                               median=medians, totalRowWaitMs=sum(s[4] for s in batch)))
    return groups


# 只引用当前临时构建中实际执行的测试方法。缺失、跳过或失败的检查均不能作为本次通过记录。
def functional_checks(methods):
    checks = {
        "captcha": ["RolePolicyHttpTests.requiresSameOriginChallengeAndConsumesItBeforeCheckingCredentials",
                    "RolePolicyHttpTests.usernameAndEmailResolveTheSameAccountAndRequireOneIdentifier",
                    "LoginCaptchasTests.expiryIncludesTheDeadlineAndRefreshesRemainIndependentAcrossTabs"],
        "renewal": ["RolePolicyHttpTests.protectsCookieOperationsAndRotatesRefreshCredentials"],
        "personalFolder": ["ContentSecurityTests.managesPersonalFoldersWithoutLeakingParentsOrNeighboringFiles"],
        "accessSummary": ["FileWorkflowTests.remainingAccessShowsOnlyMyInvitations"],
        "revocation": ["FileWorkflowTests.measuresCommittedRevocationsAndComparesHistoryReads",
                       "ShareAuthorityTests.oneReadPerChangePreservesStartTimesAndActions"],
    }
    if not all(methods.get(name, 0) for names in checks.values() for name in names):
        raise RuntimeError("缺少同一构建的必要功能回归")
    return checks


# 在临时源码副本执行普通回归或 HTTPS 专项。读取测试报告，缺少必测类或有失败、跳过时中断。
def verify(build, env, transport=False):
    # 只允许 Maven 本地依赖。单独启动 HTTPS，避免真实握手用例被普通测试环境跳过。
    options = ["-Dtest=SecurityTransportDrill"] if transport else []
    start = time.monotonic()
    result = subprocess.run(["mvn", "-o", "-B", "-ntp", "-DargLine=-Djava.awt.headless=true", *options, "test"],
                            cwd=build, env=env, capture_output=True, timeout=240)
    counts = [0, 0, 0, 0]
    classes, methods = {}, {}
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
            # 参数值可能包含测试输入，仅汇总项目内规范的方法名，不复制参数、日志或请求详情。
            method = case.attrib["name"].split("(", 1)[0].split("[", 1)[0]
            if re.fullmatch(r"[A-Za-z0-9_]+", method):
                key = name + "." + method
                methods[key] = methods.get(key, 0) + 1
            if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
                print("需复查", name, file=sys.stderr)
    required = {"SecurityTransportDrill"} if transport else {
        "ContentSecurityTests", "MySqlFoundationTests", "RolePolicyHttpTests", "WorkflowQueriesTests", "FileWorkflowTests",
        "EncryptedStorageCoverageTests", "ApiEventFilterTests", "ClassificationPolicyTests",
        "LocalTextClassificationTests"}
    print("真实 HTTPS" if transport else "后端回归", "共 %d 项，失败 %d，错误 %d，跳过 %d" % tuple(counts), file=sys.stderr)
    if result.returncode or any(not classes.get(name) for name in required) or any(counts[1:]):
        raise RuntimeError("专项验收未通过。请核对本机 Java 21、Maven 离线缓存、测试类及构建状态。")
    summary = dict(tests=counts[0], failures=counts[1], errors=counts[2], skipped=counts[3], suites=classes,
                   methods=methods, seconds=round(time.monotonic() - start, 3))
    if not transport:
        summary["functionalChecks"] = functional_checks(methods)
        summary["revocationTimings"] = revocation_timings(result.stdout)
        # 此处只接收专项测试发出的合成样例、密级和时间。既不保留模型原始输出，也不解析合成正文。
        pattern = (rb"^MIYU_CLASSIFICATION (PUBLIC_NOTICE|INTERNAL_GUIDE|CONFIDENTIAL_RECORD|RESTRICTED_POLICY) "
                   rb"(AVAILABLE|UNAVAILABLE) (NONE|PUBLIC|INTERNAL|CONFIDENTIAL|RESTRICTED) "
                   rb"(PUBLIC|INTERNAL|CONFIDENTIAL|RESTRICTED) ([0-9]+)$")
        rows = re.findall(pattern, result.stdout, re.MULTILINE)
        expected = b"AVAILABLE" if "MIYU_ISOLATED_MODEL_DIRECTORY" in env else b"UNAVAILABLE"
        if len(rows) != 4 or len({r[0] for r in rows}) != 4 or any(r[1] != expected for r in rows):
            raise RuntimeError("分级样例或推理来源与本次配置不符")
        summary["classification"] = [
            dict(sample=sample.decode(), status=status.decode(), suggested=None if level == b"NONE" else level.decode(),
                 confirmed=chosen.decode(), serviceMicros=int(duration)) for sample, status, level, chosen, duration in rows]
    return summary


# 隔离源码、数据库和证书，依次验证数据层与真实传输层，最终只返回脱敏计数和源码指纹。
def check(root, with_model=False):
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
                   MIYU_HTTPS_DIRECTORY=str(certs), MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"),
                   MIYU_HUTB_CORPUS_ROOT=str(root / "empty"), MIYU_HUTB_FACULTY_INDEX=str(root / "unused.tsv"))
        # 普通回归走模型缺席的降级路径。显式验收时仅复制已训练的合成分类器，
        # 不加载任何日常数据库、业务原件、校园语料和外部模型凭据。
        if with_model:
            dst = stage_classifier(root)
            env["MIYU_ISOLATED_MODEL_DIRECTORY"] = str(dst.parent)
            summary["modelVersion"] = dst.name
            summary["classifierSha256"] = hashlib.sha256((dst / "miyu-classifier").read_bytes()).hexdigest()
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})
        summary["regression"] = verify(build, env)
        env.pop("MIYU_ISOLATED_MODEL_DIRECTORY", None)
        run([BACKEND / "local/https/prepare.sh"], root, env)
        load_selected(env, certs / "runtime.env", {"MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY"})
        load_selected(env, certs / "demo.env", {"MIYU_DEMO_" + role for role in
                                                ("OWNER", "APPLICANT", "ADMIN", "AUDITOR", "SUPERADMIN")})
        env["MIYU_ISOLATED_HTTPS"] = "true"
        env["MIYU_HTTPS_EVENTS"] = str(root / "api-events")
        summary["https"] = verify(build, env, transport=True)
        # 保留原始请求记录只会让这次合成测试的关联编号进入交付物。仅汇总五列格式与结果分布。
        events = {}
        request_ids = set()
        for archive in sorted((root / "api-events").glob("*.tsv")):
            for row in archive.read_text(encoding="ascii").splitlines():
                fields = row.split("\t")
                if len(fields) != 5 or fields[0][:10] != archive.stem or fields[2] not in {"AUTH", "FILE", "SHARE", "OTHER"}:
                    raise RuntimeError("请求事件字段或归档日期错误")
                try:
                    event_time = datetime.datetime.fromisoformat(fields[0])
                    trace = uuid.UUID(fields[1])
                except ValueError:
                    raise RuntimeError("请求事件缺少有效时间或请求编号") from None
                if (not fields[0].endswith("Z") or event_time.utcoffset() != datetime.timedelta(0)
                        or str(trace) != fields[1] or trace.version != 4 or trace in request_ids):
                    raise RuntimeError("请求事件时间、编号或唯一性异常")
                request_ids.add(trace)
                if fields[3] not in {"GET", "POST"} or fields[4] not in {"200", "400", "401", "403", "404"}:
                    raise RuntimeError("请求事件方法或状态不在本次测试范围内")
                events[fields[4]] = events.get(fields[4], 0) + 1
        # 对照发起 HTTP 请求的四个场景。账号摘要测试仅查数据库与服务，明文请求由容器终止。
        if events != {"200": 10, "400": 3, "401": 2, "403": 4}:
            raise RuntimeError("请求事件分布与预定 HTTPS 场景不符")
        summary["apiEventsByStatus"] = events
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", action="store_true", help="全部通过且环境回收后，向标准输出写入脱敏 JSON")
    parser.add_argument("--with-model", action="store_true", help="显式复验本机合成 TXT 模型，推理不可用时失败")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        if sys.platform == "darwin":
            BASE["JAVA_HOME"] = run(["/usr/libexec/java_home", "-v", "21"], "/tmp", BASE).decode().strip()
        with tempfile.TemporaryDirectory(prefix="miyu-security-", dir="/tmp") as directory:
            evidence = check(Path(directory), args.with_model)
        evidence["completedAt"] = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")
        print("本机后端与传输验收通过，临时数据库、正文及证书已回收。", file=sys.stderr)
        if args.json:
            print(json.dumps(evidence, indent=2, sort_keys=True))
    except subprocess.CalledProcessError as error:
        sys.exit(f"准备环境失败，{Path(error.cmd[0]).name} 退出码 {error.returncode}。")
    except (OSError, RuntimeError, subprocess.TimeoutExpired, ET.ParseError) as error:
        sys.exit(f"验收中止，{error}")
