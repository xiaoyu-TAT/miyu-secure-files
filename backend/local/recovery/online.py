#!/usr/bin/env python3
"""持续写入的本机恢复演练。运行 python3 -IB backend/local/recovery/online.py，不接收外部资源。

online 建立两套临时库，OnlineRecoveryDrill 在源库追加版本。capture 淘汰撤权前的候选，
从新快照确定密文集合。verify 核对有序审计和恢复后逐版读取，不用源库的最新版本替代恢复点。
"""
import base64
from collections import namedtuple
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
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
from recovery.drill import (BACKEND, BASE, counts, dump, isolated_mysql, objects, restore_sql, snapshot_cipher)
from recovery.journey import check_cleanup, database_identity, environment, require
from security_check import fingerprint, load_selected


def now():
    return datetime.now(timezone.utc).isoformat(timespec="microseconds")


def phase(build, markers, state, port, key, name):
    """仅从本轮临时目录传入应用和迁移账号。核验测试确实执行，错误只输出类名或源码行号。"""
    env = dict(BASE, MIYU_DB_PORT=port, MIYU_FILE_STORAGE_KEY=key, MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"),
               MIYU_ONLINE_MARKERS=str(markers), MIYU_ONLINE_PHASE=name, MIYU_HUTB_KNOWLEDGE="false")
    load_selected(env, state / "mysql.env", {"MIYU_DB_APP_PASSWORD", "MIYU_DB_MIGRATION_PASSWORD"})
    suite = build / "target/surefire-reports/TEST-com.miyu.backend.service.OnlineRecoveryDrill.xml"
    suite.unlink(missing_ok=True)
    result = subprocess.run(["mvn", "-o", "-B", "-ntp", "-Dtest=OnlineRecoveryDrill", "test"],
                            cwd=build, env=env, capture_output=True, timeout=240)
    if result.returncode:
        errors = re.findall(rb"([A-Za-z]+(?:Exception|Error)|\w+\.java:\[?\d+)", result.stdout)
        raise RuntimeError(name + "Maven " + " ".join(sorted({e.decode("ascii") for e in errors})[:12]))
    require(suite.is_file(), name + "MissingTest")
    report = ET.parse(suite).getroot()
    require([int(report.get(k)) for k in ("tests", "failures", "errors", "skipped")] == [1, 0, 0, 0],
            name + "TestResult")


def await_writer(writer, predicate, name):
    """等候业务提交标志。启动失败、提前退出或超时不能误记为写入与备份交叠。"""
    deadline = time.monotonic() + 120
    while not predicate():
        if writer.done():
            writer.result()
            raise RuntimeError("writerExited")
        require(time.monotonic() < deadline, name)
        time.sleep(0.01)


def committed(markers):
    return sum(1 for _ in markers.glob("*.committed"))


def window(markers, operation):
    """记录宿主机观察的操作区间及其间新增的提交标志数，不伪造 InnoDB 读视图的精确时刻。"""
    start = now()
    initial = committed(markers)
    result = operation()
    delta = committed(markers) - initial
    end = now()
    require(delta > 0, "noConcurrentWrites")
    return result, dict(startUtc=start, endUtc=end, observedAppends=delta)


def acl(mysql):
    """本演练仅涉及直接授权。保留授权编号、授予范围和撤销时刻等全部字段用于内部比较。"""
    return mysql("mysql", "-NBe", "SELECT * FROM file_acl ORDER BY id")


def versions(mysql):
    """仅有一份合成文件。版本编号、对象键、摘要和其余元数据必须与源库同一段记录一致。"""
    # 二进制摘要与随机数可能含回车，先编码再按行切分，避免把一个版本误拆成多条记录。
    return mysql("mysql", "-NBe", """
        SELECT id, file_id, uploaded_by, version_number, storage_key, media_type, size_bytes,
               HEX(sha256), HEX(cipher_nonce), integrity_status, created_at, last_checked_at, note, restore_from_id
        FROM file_versions ORDER BY version_number
        """).splitlines()


def events(mysql):
    """同一写入者顺序提交，时间相同时沿用审计查询的编号次序。完整行只在内存比对。"""
    return mysql("mysql", "-NBe", """
        SELECT action, outcome, acl_id, reason_code, request_id, actor_id, target_id, version_id,
               occurred_at, alert_id, download_level, risk, e.* FROM audit_events e ORDER BY e.occurred_at, e.id
        """).splitlines()


def copy_manifest(source, target, keys, writer, markers):
    """仅复制已提交版本对应的不可变对象。拒绝非规范键、重复键、缺失对象及不一致的密文。"""
    require(len(keys) >= 2 and len(set(keys)) == len(keys), "manifestSize")
    digests = {}
    for index, key in enumerate(keys):
        require(str(uuid.UUID(key)) == key, "storageKey")
        path = source / key
        require(path.is_file() and not path.is_symlink(), "missingObject")
        digests[key] = hashlib.sha256(path.read_bytes()).digest()
        shutil.copyfile(path, target / key)
        if index == 0:
            # 用提交标志构造确定性交错，小样本复制也必须跨过一次完整的新版本写入。
            threshold = committed(markers) + 2
            await_writer(writer, lambda: committed(markers) >= threshold, "copyOverlap")
    require(objects(target) == digests, "ciphertextMismatch")
    return digests


def capture(root, source, target, mysql, restored, markers, writer, report):
    """在首个候选导出后触发撤权。权限状态改变即丢弃候选，第二次仍变化则本轮失败。"""
    await_writer(writer, lambda: committed(markers) >= 1, "firstAppend")
    before = acl(mysql)
    sql, report["discardedCandidate"] = window(markers, lambda: dump(mysql))
    (markers / "revoke").touch()
    await_writer(writer, lambda: (markers / "revoked").is_file(), "revoke")
    report["revocationObservedUtc"] = now()
    required = acl(mysql)
    require(before and required != before and counts(mysql)[3:5] == ["0", "1"], "staleCandidateExpected")
    del sql

    sql, report["database"] = window(markers, lambda: dump(mysql))
    require(acl(mysql) == required, "authorityChangedDuringDump")
    key = secrets.token_bytes(32)
    digest = hashlib.sha256(sql).digest()
    sealed = snapshot_cipher(root, "seal", key, sql)
    del sql
    snapshot = restore_sql(root, restored, key, sealed, digest)
    require(dump(restored) == snapshot and acl(restored) == required, "restoredDatabase")
    # 清单必须来自已认证并还原的同一事务快照。随后追加的对象不能进入本轮备份。
    keys = restored("mysql", "-NBe", "SELECT storage_key FROM file_versions ORDER BY version_number").decode().split()
    archive = root / "encrypted-files"
    archive.mkdir()
    digests, report["fileCopy"] = window(markers, lambda: copy_manifest(
        source / "files", archive, keys, writer, markers))
    shutil.copytree(archive, target / "files", dirs_exist_ok=True)
    require(objects(target / "files") == digests, "restoredFiles")
    return len(keys)


def verify(mysql, restored, size, report):
    """恢复点后的追加必须在源库存在但不在恢复库。撤权及其拒绝记录必须出现在两边。"""
    saved, current = counts(restored), counts(mysql)
    require(saved[:5] == ["1", str(size), "0", "0", "1"] and acl(mysql) == acl(restored), "restoredAcl")
    after = int(current[1]) - size
    require(after > 0, "postSnapshotAppends")
    require(versions(restored) == versions(mysql)[:size], "versionPrefix")
    history, source = events(restored), events(mysql)
    require(history == source[:len(history)] and len(source) == len(history) + after, "orderedHistory")
    require(all(row.startswith(b"FILE_VERSION_UPLOADED\tSUCCESS\t") for row in source[len(history):]),
            "unexpectedLaterEvent")
    grant = restored("mysql", "-NBe", "SELECT id FROM file_acl WHERE revoked_at IS NOT NULL").strip()
    denied = b"FILE_DOWNLOAD\tDENIED\t" + grant + b"\tACL_REVOKED\t"
    actions = [row for row in history if not row.startswith(b"FILE_VERSION_UPLOADED\tSUCCESS\t")]
    expected = [b"FILE_UPLOAD\tSUCCESS\t", b"ACL_GRANTED\tSUCCESS\t" + grant + b"\t",
                b"FILE_DOWNLOAD\tSUCCESS\t" + grant + b"\t", b"ACL_REVOKED\tSUCCESS\t" + grant + b"\t", denied]
    require(len(history) == size + 4 and len(actions) == len(expected)
            and all(row.startswith(prefix) for row, prefix in zip(actions, expected)), "revocationHistory")
    report.update(restoredVersions=size, excludedLaterVersions=after, historicalEvents=len(history))
    return history, denied


# 前四列继续供恢复前的审计前缀断言使用。末列保留整条原始审计，不因新增解析字段缩小逐行比对范围。
Event = namedtuple("Event", "action outcome grant reason request actor file version at alert level risk raw")


def event(row):
    parts = row.split(b"\t", len(Event._fields) - 1)
    require(len(parts) == len(Event._fields), "eventShape")
    return Event(*parts)


def observed_alerts(restored):
    """单独读取实际告警的合并结果，不能用新增审计总数反推告警详情。"""
    return restored("mysql", "-NBe", """
        SELECT id, download_actor_id, file_id, version_id, reason_code, risk, status,
               occurred_at, latest_at, window_seconds, download_count, occurrences, revision
        FROM security_alerts ORDER BY id
        """).splitlines()


def check_appended(history, final, denied, ids, alerts):
    """逐次验证原件取回、每个历史版本和末次撤权拒绝。新增告警须与同一请求的下载逐笔对应。"""
    require(final[:len(history)] == history and len(final) > len(history)
            and final[len(history)].startswith(b"FILE_DOWNLOAD\tSUCCESS\t") and final[-1].startswith(denied),
            "appendedHistory")
    first = event(history[0])
    added = [event(row) for row in final[len(history):]]
    reads = [e for e in added[:-1] if e.action != b"DOWNLOAD_ALERT"]
    hits = [e for e in added[:-1] if e.action == b"DOWNLOAD_ALERT"]
    require(len(reads) == len(ids) + 1 and all(e.action == b"FILE_VERSION_DOWNLOAD" for e in reads[1:])
            and [e.version for e in reads] == [ids[-1], *reversed(ids)]
            and len({e.request for e in reads}) == len(reads)
            and all(e.outcome == b"SUCCESS" and e.actor == first.actor and e.file == first.file
                    and e.level == b"CONFIDENTIAL" for e in reads), "appendedHistory")

    # 本例全是同一所有者连续取回同一份机密文件。用真实下载时刻重算左开右闭窗口，
    # 拒绝和告警事件本身都不增加下载次数，慢环境下也不假定所有读取发生在一分钟内。
    timeline, expected = [], []
    for read in reads:
        at = datetime.fromisoformat(read.at.decode("ascii"))
        timeline.append(at)
        for seconds, threshold, reason in ((60, 3, b"SENSITIVE_DOWNLOAD_VOLUME"), (300, 10, b"DOWNLOAD_VOLUME")):
            count = sum(item > at - timedelta(seconds=seconds) for item in timeline)
            if count >= threshold:
                expected.append((read, reason, seconds, count))
                break

    # 告警和对应下载同一微秒提交，审计按随机编号排序时二者前后均可能出现。
    # 每条告警的请求、账号、目标、版本和时间都必须匹配，不接受少报、重复或串到另一次下载。
    require(len(hits) == len(expected), "downloadAlertCount")
    if not expected:
        require(not alerts, "unexpectedDownloadAlert")
        return 0
    alert_id = hits[0].alert
    require(alert_id != b"NULL", "downloadAlertIdentity")
    for hit, (read, reason, _, _) in zip(hits, expected):
        require(hit.outcome == b"SUCCESS" and hit.risk == b"HIGH" and hit.reason == reason
                and hit.alert == alert_id and hit.request == read.request and hit.actor == read.actor
                and hit.file == read.file and hit.version == read.version and hit.at == read.at,
                "downloadAlertPair")
    last, reason, seconds, count = expected[-1]
    aggregate = [alert_id, last.actor, last.file, last.version, reason, b"HIGH", b"OPEN",
                 expected[0][0].at, last.at, *[str(n).encode() for n in (seconds, count, len(hits), len(hits))]]
    require(alerts == [b"\t".join(aggregate)], "downloadAlertAggregate")
    return len(hits)


def online(root):
    """两套回环数据库和正文目录全程分开。停止源写入后再检查历史前缀，核对完成前不启动恢复端服务。"""
    build, source, target, markers = (root / name for name in ("backend", "source", "restored", "markers"))
    build.mkdir()
    markers.mkdir()
    shutil.copy(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    report = dict(backendSha256=fingerprint(build), mysqlImage=environment(build)["mysqlImage"])
    shutil.copy(Path(__file__).with_name("OnlineRecoveryDrill.java"),
                build / "src/test/java/com/miyu/backend/service")
    key = base64.b64encode(secrets.token_bytes(32)).decode()
    with isolated_mysql(source) as (mysql, port), isolated_mysql(target) as (restored, target_port):
        source_id, source_project = database_identity(root, mysql)
        target_id, target_project = database_identity(root, restored)
        require(source_id != target_id and source_project != target_project, "independentInstances")
        with ThreadPoolExecutor(max_workers=1) as executor:
            writer = executor.submit(phase, build, markers, source, port, key, "write")
            try:
                size = capture(root, source, target, mysql, restored, markers, writer, report)
            finally:
                (markers / "stop").touch()
            writer.result()
        history, denied = verify(mysql, restored, size, report)
        phase(build, markers, target, target_port, key, "verify")
        final = events(restored)
        ids = [row.split(b"\t", 1)[0] for row in versions(restored)]
        require(len(ids) == size and acl(restored) == acl(mysql), "appendedHistory")
        hits = check_appended(history, final, denied, ids, observed_alerts(restored))
        report.update(totalEvents=len(final), revokedDownload="403 ACL_REVOKED", downloadAlertEvents=hits)
    check_cleanup(root, source_project)
    check_cleanup(root, target_project)
    return report


if __name__ == "__main__":
    os.umask(0o077)
    try:
        with tempfile.TemporaryDirectory(prefix="miyu-online-", dir="/tmp") as directory:
            evidence = online(Path(directory))
        print(json.dumps(dict(evidence, cleaned=True), ensure_ascii=False, indent=2))
    except RuntimeError as error:
        sys.exit(f"持续写入演练未通过，{error}")
    except (OSError, subprocess.SubprocessError, ValueError, ET.ParseError) as error:
        sys.exit(f"持续写入演练未通过，{type(error).__name__}")
