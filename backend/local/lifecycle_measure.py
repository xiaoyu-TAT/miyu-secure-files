"""在一次性 MySQL 与独立源码副本测量换版和撤权。只输出计数、耗时、测试名和源码指纹。"""

import argparse
import base64
import json
from pathlib import Path
import re
import secrets
import shutil
import statistics
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from recovery.drill import BACKEND, BASE, isolated_mysql
from security_check import fingerprint, load_selected, read_suite

REQUIRED = {
    "LifecycleScaleDrill": {"measuresReplacementAndChecksRetirement"},
    "RevocationRaceTests": {"revokeFirstDeniesWaitingDownload", "downloadFirstRetainsItsAuditedGrant",
                            "slowPreviewDoesNotBlockAnotherFile", "independentInvitationSurvivesDirectRevoke",
                            "exhaustedTicketOnlyEndsWithCommittedReplacement"},
}


def timings(values):
    """固定 20 轮；P95 取排序后第 19 项，保留原始整数纳秒供复算。"""
    return {"medianMs": round(statistics.median(values) / 1e6, 3),
            "p95Ms": round(sorted(values)[18] / 1e6, 3), "samplesNs": values}


def collect(lines, key, fields, size):
    """整行匹配本次测试打印的非负整数，禁止转发 Maven、异常或数据库原文。"""
    pattern = re.compile(f"MIYU_{key} {size}" + r" ([0-9]+)" * fields)
    return [list(map(int, hit.groups())) for line in lines if (hit := pattern.fullmatch(line))]


def scale(lines, size):
    samples = collect(lines, "SAMPLE", 3, size)
    counts = collect(lines, "COUNT", 2, size)
    waits = collect(lines, "WAIT", 2, size)
    if [row[0] for row in samples] != list(range(1, 21)) or len(counts) != 1 or len(waits) != 1:
        raise RuntimeError(f"{size} 份分享的测量记录不全或重复")
    return {"upload": timings([row[1] for row in samples]), "activeLastPage": timings([row[2] for row in samples]),
            "uploadQuestions": counts[0][0], "trashQuestions": counts[0][1],
            "revokeElapsedMs": round(waits[0][0] / 1e6, 3), "innodbRowLockMs": waits[0][1]}


def races(lines):
    """每个受控竞争各运行一次；无竞争的邀请资格对照由 Surefire 报告确认。"""
    results = {}
    for scenario in ("REVOKE_FIRST", "READ_FIRST", "SLOW_PREVIEW"):
        rows = collect(lines, "RACE", 2, scenario)
        if len(rows) != 1:
            raise RuntimeError("并发实验的等待记录不全或重复")
        waited, other = rows[0]
        results[scenario] = {"innodbRowLockMs": waited}
        if scenario == "SLOW_PREVIEW":
            results[scenario]["otherFileRevokeMs"] = round(other / 1e6, 3)
    return results


def run_measurement(root, suites):
    build, state = root / "backend", root / "db"
    build.mkdir()
    shutil.copy(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    summary = {"backendSha256": fingerprint(build)}
    with isolated_mysql(state) as (mysql, port):
        summary["mysql"] = mysql("mysql", "-NBe", "SELECT VERSION()").decode().strip()
        env = dict(BASE, MIYU_TEST_MYSQL="true", MIYU_LIFECYCLE_MEASURE="true", MIYU_DB_PORT=port,
                   MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"), MIYU_MULTIPART_DIRECTORY=str(root / "parts"),
                   MIYU_HTTPS_DIRECTORY=str(root / "https"), MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"),
                   MIYU_HUTB_CORPUS_ROOT=str(root / "empty"), MIYU_HUTB_FACULTY_INDEX=str(root / "unused.tsv"),
                   MIYU_FILE_STORAGE_KEY=base64.b64encode(secrets.token_bytes(32)).decode())
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})
        result = subprocess.run(["mvn", "-o", "-B", "-ntp", "-DargLine=-Djava.awt.headless=true",
                                 "-Dtest=" + ",".join(suites), "test"], cwd=build, env=env,
                                capture_output=True, timeout=1200)
        lines = result.stdout.decode(errors="replace").splitlines()
        if result.returncode:
            positions = re.findall(r"\b([A-Za-z0-9]+\.java):(?:\[)?(\d+)", "\n".join(lines))
            positions.sort(key=lambda pair: pair[0].removesuffix(".java") not in REQUIRED)
            raise RuntimeError("专项未通过，源码位置 " + str(list(dict.fromkeys(positions))[:10]))
        for suite in suites:
            report = build / f"target/surefire-reports/TEST-com.miyu.backend.service.{suite}.xml"
            summary[suite] = read_suite(report, False)[2]
            if any(summary[suite].get(f"{suite}.{method}") != 1 for method in REQUIRED[suite]):
                raise RuntimeError("专项缺少必测方法或执行次数错误")
        if "LifecycleScaleDrill" in suites:
            summary["scale"] = {size: scale(lines, size) for size in (100, 1000, 10000)}
        if "RevocationRaceTests" in suites:
            summary["race"] = races(lines)
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--scale", action="store_true", help="仅运行换版、回收和排队测量，供基线复测")
    group.add_argument("--race", action="store_true", help="仅运行撤权、下载及预览竞争")
    args = parser.parse_args()
    selected = (["LifecycleScaleDrill"] if not args.race else []) + (["RevocationRaceTests"] if not args.scale else [])
    with tempfile.TemporaryDirectory(prefix="miyu-lifecycle-") as directory:
        print(json.dumps(run_measurement(Path(directory), selected), ensure_ascii=False, indent=2))
