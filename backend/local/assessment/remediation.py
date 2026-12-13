#!/usr/bin/env python3
"""只读计算密屿 SEC-08/09。输入台账、独立测评与复测记录、依赖摘要，输出脱敏 JSON。

从 summarize 读起。应用问题以测评确认清单为分母，关闭记录只能贡献分子。
工具不访问应用或网络，不执行扫描，不写入台账，也不判定证据内容的真实性。
"""
import argparse
from collections import Counter
from datetime import date, datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import re
import sys


LEDGER = Path(__file__).with_name("ledger.json")
EVIDENCE = Path(__file__).resolve().parents[3] / "docs/security-evidence"
TARGETS = {"high": 100, "medium": 95}


class InvalidRecord(ValueError):
    """仅携带固定错误说明，避免回显输入内容、私有路径或人员代号。"""


# 校验不通过时抛出统一的台账异常，阻止用不完整证据计算比例。
def require(condition, message):
    if not condition:
        raise InvalidRecord(message)


# 从 JSON 原始键值对构建字典，重复键会丢失原值，必须在解析阶段拒绝。
def unique_object(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "JSON 字段重复")
    return result


# 逐项核对字段集合，避免遗漏必须信息或混入未经审核的字段。
def fields(record, names):
    require(isinstance(record, dict) and record.keys() == set(names.split()), "记录字段不完整或含额外字段")


# 只接受规定格式的摘要，随后才可用于定位和核对证据。
def digest(value):
    require(isinstance(value, str) and re.fullmatch("[0-9a-f]{64}", value), "缺少有效 SHA-256")
    return value


# 读取普通文件，按需要核实摘要，返回解析后的记录与实际摘要。
def read_record(path, expected=None):
    require(path.is_file() and not path.is_symlink(), "记录缺失或不是普通文件")
    raw = path.read_bytes()
    actual = hashlib.sha256(raw).hexdigest()
    require(expected is None or actual == expected, "记录与登记的 SHA-256 不符")
    return json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object), actual


# 只接受年、月、日齐全且确实存在的日期。
def day(value):
    require(isinstance(value, str) and re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", value), "日期格式有误")
    return date.fromisoformat(value)


# 复算时使用非负整数，避免分母由无效值产生。
def count(value):
    # JSON 布尔值在 Python 中能参与整数运算，不允许用 true/false 代替数量或退出码。
    require(type(value) is int and value >= 0, "计数必须为非负整数")
    return value


# 限制引用编号的字符和长度，防止把自由文本带入台账关联字段。
def refs(record, names):
    for name in names.split():
        value = record[name]
        require(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,79}", value),
                "证据编号、版本或匿名角色代号有误")


def rate(target, confirmed=None, closed=None):
    """整站未测保留 null。已测零分母保留 0。两者都没有可比较的率。"""
    result = dict(targetPercent=target, confirmed=confirmed, closed=closed, ratePercent=None, meetsTarget=None)
    if confirmed is None:
        require(closed is None, "未测范围不能登记分子")
        return dict(result, status="not_measured")
    require(count(closed) <= count(confirmed), "复测关闭数超过确认数")
    if not confirmed:
        return dict(result, status="not_applicable")
    # 阈值比较不使用浮点数或显示值。百分数截断保留两位，避免 94.999% 显示成达标。
    passed = closed * 100 >= target * confirmed
    whole, part = divmod(closed * 10_000 // confirmed, 100)
    result.update(ratePercent=f"{whole}.{part:02d}", meetsTarget=passed,
                  status="met" if passed else "below_target")
    return result


def validate_closure(row, assessment, proof, completed, cutoff):
    """核对同一测评、问题、整改和修复版本。复测摘要指向独立文件，缺件时拒绝整个结果。"""
    fields(row, "findingId status fixedOn fixedBy fixedVersion fixRef retestSha256 closedOn")
    refs(row, "findingId fixedBy fixedVersion fixRef")
    require(row["status"] == "closed", "关闭表只能列入已关闭项")
    retest = proof(row["retestSha256"])
    fields(retest, "kind assessmentSha256 findingId fixedVersion fixRef reviewer retestedOn evidenceRef result")
    refs(retest, "reviewer evidenceRef")
    require(retest["kind"] == "application_retest" and retest["assessmentSha256"] == assessment
            and all(row[k] == retest[k] for k in ("findingId", "fixedVersion", "fixRef")), "复测与整改不能对应")
    require(retest["reviewer"] != row["fixedBy"] and retest["result"] == "passed", "缺少独立通过的复测")
    require(completed <= day(row["fixedOn"]) <= day(retest["retestedOn"]) <= day(row["closedOn"]) <= cutoff,
            "测评、修复、复测和关闭时间顺序有误")


# 按问题级别分别核对测评数量和独立复测结果，缺少测评时保留未测状态。
def application_rates(application, directory, cutoff):
    fields(application, "assessmentSha256 closures")
    closures = application["closures"]
    require(isinstance(closures, list), "需要关闭记录列表")
    assessment = application["assessmentSha256"]
    if assessment is None:
        require(not closures, "未测时不能登记关闭记录")
        return {level: rate(target) for level, target in TARGETS.items()}

    def proof(sha):
        # 只允许同一台账旁的摘要命名文件，不接受外部链接或记录中指定的任意路径。
        require(not directory.is_symlink(), "证据目录不可链接到其他位置")
        return read_record(directory / f"{digest(sha)}.json", sha)[0]

    report = proof(assessment)
    fields(report, "kind version completedOn assessor automatedRef manualRef confirmed findings")
    refs(report, "version assessor automatedRef manualRef")
    completed = day(report["completedOn"])
    require(report["kind"] == "application_assessment" and completed <= cutoff
            and report["automatedRef"] != report["manualRef"], "缺少有效的应用测评或分项证据")
    fields(report["confirmed"], "high medium")
    require(isinstance(report["findings"], list), "缺少确认清单")
    findings = {}
    for item in report["findings"]:
        fields(item, "id severity basisRef impactRef")
        refs(item, "id basisRef impactRef")
        identifier = item["id"]
        require(re.fullmatch(r"APP-[A-Z0-9-]+", identifier) and identifier not in findings
                and item["severity"] in TARGETS, "问题重复、编号或级别有误")
        findings[identifier] = item["severity"]
    totals = Counter(findings.values())
    require(all(totals[k] == count(report["confirmed"][k]) for k in TARGETS), "确认清单与严重度总数不符")
    closed = set()
    for row in closures:
        validate_closure(row, assessment, proof, completed, cutoff)
        identifier = row["findingId"]
        require(identifier in findings and identifier not in closed, "关闭记录重复或问题未经确认")
        closed.add(identifier)
    verified = Counter(findings[key] for key in closed)
    return {level: rate(target, totals[level], verified[level]) for level, target in TARGETS.items()}


def dependency_rates(snapshot, directory, cutoff):
    """从已留档的离线公告统计复算。若有匹配，原始匹配数不足以推断确认问题数和严重度。"""
    fields(snapshot, "date sha256")
    snapshot_day = day(snapshot["date"])
    require(snapshot_day <= cutoff, "依赖核对晚于截止日")
    record, sha = read_record(directory / f"dependencies-{snapshot_day}.json", digest(snapshot["sha256"]))
    started, ended = (datetime.fromisoformat(record[key]) for key in ("startedAt", "endedAt"))
    require(started.tzinfo and ended.tzinfo and started <= ended
            and ended.astimezone(timezone(timedelta(hours=8))).date() == snapshot_day, "依赖核对日期不符")
    require(record["mode"] == "offline" and count(record["jsonExitCode"]) == count(record["tableExitCode"]) == 0,
            "缺少成功的离线依赖核对")
    scope = record["scope"]
    fields(scope, "Maven npm")
    digest(record["runtimeJarSha256"])
    for name, source in (("Maven", "sbom"), ("npm", "lockfile")):
        require(scope[name]["source"] == source and count(scope[name]["packages"]) > 0, "依赖清单来源有误或为空")
        digest(scope[name]["inputSha256"])
        digest(scope[name]["databaseSha256"])
    packages = count(record["totalPackages"])
    matches = count(record["advisoryMatches"])
    require(packages == sum(item["packages"] for item in scope.values())
            and matches == sum(count(item["matches"]) for item in scope.values())
            and count(record["matchedRuntimeJarLibraries"]) == scope["Maven"]["packages"]
            and record["identicalFrontendLockfile"] is True, "依赖汇总或构建一致性不符")
    require(matches == 0, "依赖公告存在匹配，需另行核实、去重和分级，不能按零分母计算")
    return dict(snapshotSha256=sha, packages=packages, advisoryMatches=matches,
                rates={level: rate(target, 0, 0) for level, target in TARGETS.items()})


# 在同一截止日汇总应用和依赖两部分结果，输出仅包含允许留档的信息。
def summarize(path=LEDGER, evidence=EVIDENCE):
    ledger, sha = read_record(path)
    fields(ledger, "asOf application dependencySnapshot engineeringRechecked")
    cutoff = day(ledger["asOf"])
    app = application_rates(ledger["application"], path.parent / "proofs", cutoff)
    deps = dependency_rates(ledger["dependencySnapshot"], evidence, cutoff)
    fixes = ledger["engineeringRechecked"]
    require(isinstance(fixes, list) and all(isinstance(key, str) and re.fullmatch(r"FIX-[0-9]+", key) for key in fixes)
            and len(fixes) == len(set(fixes)), "工程整改编号有误或重复")
    return dict(asOf=cutoff.isoformat(), ledgerSha256=sha,
                application=dict(assessmentSha256=ledger["application"]["assessmentSha256"], rates=app),
                dependencies=deps, engineering=dict(rechecked=len(fixes), includedInRates=False))


# 默认读取脱敏台账，指定复核模式时再与当日留档逐字节比较。
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ledger", type=Path, default=LEDGER, help="指定脱敏台账，默认读取同目录 ledger.json")
    parser.add_argument("--check", action="store_true", help="将复算输出与同日留档逐字节比较")
    parser.add_argument("--require-targets", action="store_true", help="仅当应用两个等级都有实测分母且均达标时成功")
    args = parser.parse_args()
    try:
        result = summarize(args.ledger)
        output = json.dumps(result, ensure_ascii=False, indent=2) + "\n"
        if args.check:
            archive = EVIDENCE / f"remediation-{result['asOf']}.json"
            require(archive.read_bytes() == output.encode("utf-8"), "复算与留档不符")
        sys.stdout.write(output)
        if args.require_targets and any(item["meetsTarget"] is not True for item in result["application"]["rates"].values()):
            print("应用修复率尚不能确认全部达标。", file=sys.stderr)
            return 1
    except InvalidRecord as error:
        print(f"无法统计，{error}。", file=sys.stderr)
        return 2
    except (OSError, ValueError, TypeError, KeyError, RecursionError):
        print("无法统计，文件不可读或记录格式无效。", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
