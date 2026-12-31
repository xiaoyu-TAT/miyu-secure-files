#!/usr/bin/env python3
"""本机同文件验收。执行 python3 -B backend/local/recovery/journey.py，标准输出只有脱敏 JSON。

阅读顺序为 journey → phase → SecurityJourneyDrill → summarize。两次 Spring Boot 均在源码副本
离线构建。复用恢复演练的隔离库和加密快照，不接受已有实例、文件、账号、密钥或外部模型参数。
"""
import contextlib
from collections import Counter
import datetime
import hashlib
import io
import json
import os
from pathlib import Path
import platform
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from recovery.drill import (BACKEND, BASE, MYSQL, counts, dump, isolated_mysql, objects,
                            reject_corrupt_snapshot, restore_sql, run, snapshot_cipher)
from security_check import fingerprint, load_selected

ROUTES = ("FILE_PREVIEW", "FILE_DOWNLOAD", "FILE_VERSION_DOWNLOAD", "SHARE_PREVIEW", "SHARE_DOWNLOAD")
# 先约定必须入业务审计的操作，再按实际已认证请求逐项算分母。查询类操作和匿名拦截另核对请求档。
AUDITED = set(ROUTES) | {"LOGIN", "CLASSIFICATION_SUGGESTION", "FILE_UPLOAD", "FILE_VERSION_UPLOADED",
                         "FILE_DETAIL", "ACCESS_REQUEST_SUBMITTED", "ACCESS_REQUEST_APPROVED", "ACL_REVOKED",
                         "SHARE_CREATED", "SHARE_REDEEM", "SHARE_REVOKED", "AUDIT_EXPORT"}
WORK = BACKEND.parent / ".local/secure-closeout/journey"


def require(ok, check):
    """诊断只接收固定检查名，不使用命令参数、请求体及数据库内容。"""
    if not ok:
        raise RuntimeError(check)


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")


def environment(build):
    """先记录被测副本的指纹和工具版本。本项用 JDK HTTP 客户端，不计入浏览器回归。"""
    if sys.platform == "darwin":
        BASE["JAVA_HOME"] = run(["/usr/libexec/java_home", "-v", "21"], build, BASE).decode().strip()
        for directory in ("/opt/homebrew/opt/openssl@3/bin", "/usr/local/opt/openssl@3/bin"):
            if (Path(directory) / "openssl").is_file():
                BASE["PATH"] = directory + os.pathsep + BASE["PATH"]
                break
    if BASE.get("JAVA_HOME"):
        BASE["PATH"] = str(Path(BASE["JAVA_HOME"]) / "bin") + os.pathsep + BASE["PATH"]
    java = run(["java", "--version"], build, BASE).decode().splitlines()[0]
    require(re.search(r"\b21(?:\.|\b)", java), "jdk21")
    # 固定使用本机已有镜像，缺失时不让 Compose 自动拉取。
    endpoint = run(["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"], build, BASE)
    require(endpoint.startswith(b"unix://"), "localDocker")
    image = re.search(r"(?m)^\s*image:\s*(mysql:8\.4\.[\d.]+)\s*$", (MYSQL / "compose.yaml").read_text())
    require(image, "mysqlImage")
    run(["docker", "image", "inspect", "--format", "{{.Id}}", image.group(1)], build, BASE)
    pom = ET.parse(build / "pom.xml")
    return dict(os=platform.system(), osVersion=platform.mac_ver()[0] or platform.release(),
                architecture=platform.machine(), java=java, python=platform.python_version(),
                maven=run(["mvn", "-o", "-B", "--version"], build, BASE).decode().splitlines()[0],
                node=run(["node", "-v"], build, BASE).decode().strip(), browser=None,
                springBoot=pom.findtext("{*}parent/{*}version"), mysqlImage=image.group(1),
                openssl=run(["openssl", "version"], build, BASE).decode().strip(),
                compose=run(["docker", "compose", "version"], build, BASE).decode().strip())


def check_requests(state, steps):
    """每条 HTTPS 响应均应在精简请求档中出现一次，含匿名拒绝。明文在 TLS 端口被终止，无应用请求号。"""
    expected = {}
    for step in steps:
        for call in step["calls"]:
            if "requestId" not in call:
                require(call["business"] == "PLAINTEXT_REFUSED", "missingRequestId")
                continue
            trace = call["requestId"]
            require(uuid.UUID(trace).version == 4 and trace not in expected, "uniqueRequestId")
            expected[trace] = (call["group"], call["method"], call["http"])
    observed = {}
    for archive in sorted((state / "api-events").glob("*.tsv")):
        for row in archive.read_text(encoding="ascii").splitlines():
            stamp, trace, group, method, status = row.split("\t")
            require(stamp.endswith("Z") and datetime.datetime.fromisoformat(stamp).date().isoformat() == archive.stem,
                    "requestTime")
            require(trace not in observed and group in {"AUTH", "FILE", "SHARE", "OTHER"}, "requestShape")
            observed[trace] = (group, method, int(status))
    require(observed == expected, "requestCorrelation")
    return len(observed)


def phase(build, state, port, settings, name, evidence):
    """两阶段均显式运行且校验 Surefire 结果。恢复库禁用账号初始化，原有数据缺失时必须失败。"""
    report = build.parent / (name + ".json")
    env = dict(settings, MIYU_DB_PORT=port, MIYU_JOURNEY_PHASE=name, MIYU_DEMO_ENABLED=str(name == "source").lower(),
               MIYU_JOURNEY_REPORT=str(report), MIYU_JOURNEY_SOURCE=str(build.parent / "source.json"),
               MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"), MIYU_HTTPS_EVENTS=str(state / "api-events"))
    load_selected(env, state / "mysql.env", {"MIYU_DB_APP_PASSWORD", "MIYU_DB_MIGRATION_PASSWORD"})
    suite = build / "target/surefire-reports/TEST-com.miyu.backend.security.SecurityJourneyDrill.xml"
    suite.unlink(missing_ok=True)
    started = time.monotonic()
    result = subprocess.run(["mvn", "-o", "-B", "-ntp", "-DargLine=-Djava.awt.headless=true",
                             "-Dtest=SecurityJourneyDrill", "test"], cwd=build, env=env, capture_output=True, timeout=240)
    data = json.loads(report.read_text(encoding="utf-8")) if report.is_file() else {}
    evidence["steps"].extend(data.get("steps", []))
    if result.returncode:
        if "failedStep" in data:
            evidence["failure"] = {k: data[k] for k in ("failedStep", "failureClass", "lines")}
        else:
            # 编译和初始化失败时也仅取类名、源码行，禁止直接转发 Spring 或 Maven 的原始消息。
            matches = re.findall(rb"([A-Za-z]+(?:Exception|Error)|\w+\.java:\[\d+,\d+\])", result.stdout)
            evidence["diagnostic"] = sorted(set(m.decode("ascii") for m in matches))[:12]
        raise RuntimeError(name + "Maven")
    require(suite.is_file() and data, "missingEvidence")
    xml = ET.parse(suite).getroot()
    require([int(xml.get(k)) for k in ("tests", "failures", "errors", "skipped")] == [1, 0, 0, 0], "surefire")
    require(not any(p.is_file() for p in Path(env["MIYU_MULTIPART_DIRECTORY"]).rglob("*")), "multipartCleanup")
    requests = check_requests(state, data["steps"])
    audited = [c["audit"] for s in data["steps"] for c in s["calls"] if "audit" in c]
    require(len(audited) == data["auditChecked"] == len({a["id"] for a in audited}), "auditCardinality")
    # 后台任务没有 HTTP 请求，不向请求档虚构一行。源库应分别索引首版及换版，恢复库只重载内存。
    background = [a for s in data["steps"] for a in s.get("backgroundAudits", [])]
    expected_versions = data["versionIds"] if name == "source" else []
    require(len(background) == data["backgroundAuditChecked"] == len(expected_versions)
            and [a["versionId"] for a in background] == expected_versions
            and all(a["action"] == "FILE_INDEX_LOCAL" and a["outcome"] == "SUCCESS"
                    and a["targetId"] == data["fileId"] and a.get("actorId") is None
                    and a["permissions"] == [] for a in background), "indexAudit")
    if name == "source":
        require(len(expected_versions) == 2 and data["auditTotal"] == len(audited) + len(background),
                "sourceAuditTotal")
        require(data["exportedFileEvents"] == len(background) + sum(a.get("targetId") == data["fileId"] for a in audited),
                "exportCardinality")
    evidence["phases"][name] = dict(httpsRequests=requests, auditChecked=len(audited),
                                     backgroundAuditChecked=len(background),
                                     auditTotal=data["auditTotal"], elapsedSeconds=round(time.monotonic() - started, 3))
    return data


def database_identity(root, mysql):
    """通过当前一次性库自身取得容器标识，仅检查属于该随机项目的资源。实例标识不进入报告。"""
    container, server = mysql("mysql", "-NBe", "SELECT @@hostname, @@server_uuid").decode().split()
    require(re.fullmatch("[0-9a-f]{12}", container) and str(uuid.UUID(server)) == server, "databaseIdentity")
    project = run(["docker", "inspect", "--type", "container", "--format",
                   '{{index .Config.Labels "com.docker.compose.project"}}', container], root, BASE).decode().strip()
    require(re.fullmatch("miyu-recovery-[0-9a-f]{24}", project), "composeIsolation")
    return server, project


def check_cleanup(root, project):
    """只读确认本轮 Compose 已回收容器、卷和网络。清理仍全部交给 isolated_mysql 的 finally。"""
    for command in (["container", "ls", "-aq"], ["network", "ls", "-q"], ["volume", "ls", "-q"]):
        remaining = run(["docker", *command, "--filter", "label=com.docker.compose.project=" + project], root, BASE)
        require(not remaining.strip(), "composeCleanup")


def journey(root, evidence):
    """停写时取快照。回收源容器和正文后才建目标库，先拒绝损坏副本，再认证并导入完整快照。"""
    build, source, target, certs = (root / d for d in ("backend", "source", "restored", "https"))
    build.mkdir()
    shutil.copy(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    evidence["backendSha256"] = fingerprint(build)
    evidence["scriptSha256"] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
    evidence["environment"] = environment(build)
    # 只复制内置合成分类器。缺少模型时仍验证手动上传和后续链路，模型步骤单独标记未通过。
    model = BACKEND / ".local/classification/miyu-zh-v1"
    if model.is_dir():
        require(not model.is_symlink() and not any(p.is_symlink() for p in model.rglob("*")), "modelSymlink")
        shutil.copytree(model, root / "classification" / model.name)
    settings = dict(BASE, MIYU_HTTPS_DIRECTORY=str(certs), MIYU_MULTIPART_DIRECTORY=str(root / "parts"),
                    MIYU_LOCAL_CLASSIFIER="true", MIYU_CLASSIFICATION_DIRECTORY=str(root / "classification"),
                    # 两轮均由真实调度器完成本地解析。不使用开发机的外发凭证或提供商。
                    MIYU_SEARCH_DELAY_MS="500", MIYU_ENTERPRISE_AI="false", MIYU_ENTERPRISE_AI_HOME=str(root / "unused"),
                    MIYU_HUTB_KNOWLEDGE="false", MIYU_HUTB_CORPUS_ROOT=str(root / "unused"),
                    MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"))
    run([BACKEND / "local/https/prepare.sh"], root, settings)
    load_selected(settings, certs / "runtime.env", {"MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY"})
    load_selected(settings, certs / "demo.env", {"MIYU_DEMO_" + key for key in
                                                ("OWNER", "APPLICANT", "ADMIN", "AUDITOR", "SUPERADMIN")})
    sql_key = secrets.token_bytes(32)
    with isolated_mysql(source) as (mysql, port):
        source_id, source_project = database_identity(root, mysql)
        evidence["environment"]["mysql"] = mysql("mysql", "-NBe", "SELECT VERSION()").decode().strip()
        first = phase(build, source, port, settings, "source", evidence)
        before = counts(mysql)
        original = objects(source / "files")
        require(before == ["1", "2", "3", "0", "1", str(first["auditTotal"])] and len(original) == 2,
                "sourceState")
        sql = dump(mysql)
        digest = hashlib.sha256(sql).digest()
        encrypted = snapshot_cipher(root, "seal", sql_key, sql)
        del sql
        shutil.copytree(source / "files", root / "encrypted-files")
    check_cleanup(root, source_project)
    shutil.rmtree(source)
    with isolated_mysql(target) as (mysql, port):
        target_id, target_project = database_identity(root, mysql)
        require(source_id != target_id and source_project != target_project, "independentRestore")
        with contextlib.redirect_stdout(io.StringIO()):
            reject_corrupt_snapshot(root, mysql, sql_key, encrypted, digest)
        expected = restore_sql(root, mysql, sql_key, encrypted, digest)
        shutil.copytree(root / "encrypted-files", target / "files", dirs_exist_ok=True)
        require(dump(mysql) == expected and before == counts(mysql) and original == objects(target / "files"),
                "restoredSnapshot")
        del expected
        second = phase(build, target, port, settings, "restored", evidence)
        require(all(first[key] == second[key] for key in ("fileId", "versionIds", "shareId", "encryptedVersions")),
                "sameObject")
        require(second["auditTotal"] == first["auditTotal"] + second["auditChecked"]
                and counts(mysql) == before[:-1] + [str(second["auditTotal"])], "restoredHistory")
        reloaded = (first["currentGeneration"] == second["currentGeneration"]
                    and datetime.datetime.fromisoformat(second["indexUpdatedAt"])
                    > datetime.datetime.fromisoformat(first["indexUpdatedAt"]))
        duplicates = second["indexEventCount"] - first["backgroundAuditChecked"]
        require(reloaded and duplicates == 0, "indexReload")
        evidence.update({key: first[key] for key in ("fileId", "versionIds", "shareId", "classification",
                                                      "encryptedVersions", "exportedFileEvents", "expiresAt")})
        evidence["recovery"] = dict(distinctInstances=True, corruptSnapshotRejected=True,
                                    emptyAfterRejection=True, sameLogicalDump=True,
                                    sameCiphertext=True, verifiedVersions=second["encryptedVersions"],
                                    restoredRoles=5, expiredAcl=2, revokedAcl=1, activeAcl=0, revokedShares=1,
                                    historicalEvents=first["auditTotal"], newEvents=second["auditChecked"],
                                    httpEvents=first["auditChecked"] + second["auditChecked"],
                                    backgroundEvents=first["backgroundAuditChecked"], indexReloaded=reloaded,
                                    duplicateIndexEvents=duplicates,
                                    totalEvents=second["auditTotal"])
    check_cleanup(root, target_project)


def summarize(evidence):
    """统计按版本、入口、请求或事件分别计数。到期与唯一撤权只取对应步骤，恢复和分享独立性另列。"""
    steps = evidence["steps"]
    require([s["number"] for s in steps] == list(range(1, 27)), "stepOrder")
    for index, step in enumerate(steps):
        step["http"] = [c["http"] for c in step["calls"]]
        step["business"] = [c["business"] for c in step["calls"]]
        step["audit"] = [c["audit"]["action"] + "/" + c["audit"]["outcome"] for c in step["calls"] if "audit" in c]
        step["evidence"] = "#/steps/" + str(index)
    calls = [c for s in steps for c in s["calls"]]
    protected = [c for c in calls if c["operation"] in ROUTES and "tls" in c]
    routes = {}
    for route in ROUTES:
        matches = [c for c in protected if c["operation"] == route]
        positive = [c for c in matches if c["http"] == 200]
        denied = [c for c in matches if c["http"] >= 400 and "audit" in c]
        anonymous = [c for c in matches if c["role"] == "ANONYMOUS"]
        plain = [c for c in calls if c["operation"] == route and "tls" not in c]
        require(positive and denied and len(anonymous) == len(plain) == 1, "fiveRoutes")
        require(all(c["body"] == "NONE" for c in denied + anonymous + plain), "noBodyOnRefusal")
        routes[route] = dict(tls=sorted({c["tls"] for c in matches}), certificateTrusted=True, hostMatched=True,
                             delivered=[c["http"] for c in positive], contentChecks=sorted({c["body"] for c in positive}),
                             denied=[c["http"] for c in denied], anonymous=anonymous[0]["http"], plain=plain[0]["http"],
                             deniedWithContent=0)
    evidence["routes"] = routes
    refused = [c for c in protected if c["http"] >= 400]
    planned = [c for c in calls if c["role"] != "ANONYMOUS" and c["operation"] in AUDITED]
    checked = [c["audit"] for c in calls if "audit" in c]
    background = [a for s in steps for a in s.get("backgroundAudits", [])]
    # SEC-05 继续计算应记账的认证请求。索引另算，以两个上传版本为分母，不能把系统动作凑到 HTTP 成功率里。
    require({c["requestId"] for c in planned} == {a["requestId"] for a in checked}
            and len(planned) == len(checked) == evidence["recovery"]["httpEvents"], "auditTrace")
    require(len(background) == len(evidence["versionIds"]) == evidence["recovery"]["backgroundEvents"]
            and len(checked) + len(background) == len({a["id"] for a in checked + background})
            == evidence["recovery"]["totalEvents"], "independentAuditTotals")
    evidence["auditByAction"] = dict(sorted(Counter(c["operation"] for c in planned).items()))
    evidence["backgroundAuditByAction"] = dict(sorted(Counter(a["action"] for a in background).items()))
    traces = [c["requestId"] for c in calls if "requestId" in c] + [a["requestId"] for a in background]
    require(len(traces) == len(set(traces)) and all(uuid.UUID(t).version == 4 for t in traces), "globalRequestIds")
    metrics = {"SEC-01": (evidence["encryptedVersions"], len(evidence["versionIds"])),
               "SEC-02": (len(routes), 5), "SEC-03": (len(routes), 5),
               "SEC-04": (sum(c["body"] != "NONE" for c in refused), len(refused)),
               "SEC-05": (len(checked), len(planned)),
               "SEC-10": (1, 1)}
    for indicator, step, code in (("SEC-06", 16, "ACL_EXPIRED"), ("SEC-07", 18, "ACL_REVOKED")):
        attempts = [c for c in steps[step - 1]["calls"] if c["operation"] in ROUTES]
        if indicator == "SEC-06":
            # 先验证临界点的前一微秒，再单独统计三次到期请求。
            cutoff = datetime.datetime.fromisoformat(evidence["expiresAt"])
            observed = [datetime.datetime.fromisoformat(c["audit"]["occurredAt"]) for c in attempts]
            require(len(attempts) == 4 and attempts[0]["http"] == 200
                    and observed == [cutoff - datetime.timedelta(microseconds=1)] + [cutoff] * 3, "beforeExpiry")
            attempts = attempts[1:]
        require(len(attempts) == 3 and {c["operation"] for c in attempts} == set(ROUTES[:3]), "directAttempts")
        require(steps[step - 1]["database"]["activeAcl"] == 0
                and steps[step - 2]["database"]["activeAcl"] == (2 if indicator == "SEC-06" else 1), "aclState")
        metrics[indicator] = (sum(c["http"] == 403 and c["business"] == code and c["body"] == "NONE"
                                  for c in attempts), len(attempts))
    evidence["metrics"] = {key: dict(numerator=n, denominator=d) for key, (n, d) in sorted(metrics.items())}
    evidence["anonymousDenials"] = sum(c["role"] == "ANONYMOUS" for c in refused)
    evidence["authenticatedDenials"] = len(refused) - evidence["anonymousDenials"]


def main():
    os.umask(0o077)
    begin = time.monotonic()
    evidence = dict(startedAt=now(), scope="同一合成 TXT · 26 步 · 真实 HTTPS、独立 MySQL 与隔离恢复",
                    phases={}, steps=[], completed=False)
    try:
        WORK.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="trial-", dir=WORK) as folder:
            journey(Path(folder), evidence)
        evidence["cleanupVerified"] = not Path(folder).exists()
        require(evidence["cleanupVerified"], "temporaryFiles")
        summarize(evidence)
        evidence["completed"] = all(step["passed"] for step in evidence["steps"])
    except Exception as error:
        # 不打印命令明文、文件路径、异常消息和原始报告。仅展示非敏感分类及预定义检查名。
        evidence["error"] = type(error).__name__
        if type(error) is RuntimeError and re.fullmatch(r"[a-zA-Z0-9]{1,50}", str(error)):
            evidence["check"] = str(error)
        if isinstance(error, subprocess.CalledProcessError):
            evidence.update(command=Path(error.cmd[0]).name, exitCode=error.returncode)
    passed = sum(s["passed"] for s in evidence["steps"])
    failed = len(evidence["steps"]) - passed + int("failure" in evidence)
    evidence.update(finishedAt=now(), elapsedSeconds=round(time.monotonic() - begin, 3),
                    totals=dict(total=26, passed=passed, failed=failed, skipped=0, notRun=26 - passed - failed))
    print(json.dumps(evidence, ensure_ascii=False, indent=2))
    return 0 if evidence["completed"] else 1


if __name__ == "__main__":
    sys.exit(main())
