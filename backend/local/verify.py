"""密屿统一验证入口。先读 plan 的检查范围，再读 execute 的阻断条件和 proof 的脱敏规则。
各服务脚本负责自己创建的临时实例和 finally 回收。这里不启动日常服务，不访问业务凭据。
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

LOCAL = Path(__file__).resolve().parent
ROOT = LOCAL.parents[1]
sys.path.insert(0, str(LOCAL))
from security_check import fingerprint, read_suite, functional_checks

MODES = ("quick", "backend", "browser", "knowledge", "model", "recovery", "observer", "full")
LIGHT = ("IntervalCoverageTest", "ShareAuthorityTests", "RolePolicyRulesTests", "FileAccessSummaryTests",
         "HutbKnowledgeServiceTests", "HutbKnowledgeStoreTests", "FileErrorResponseTests", "ApiEventFilterTests")
ENV = {k: os.environ[k] for k in ("PATH", "HOME", "JAVA_HOME", "LANG", "MIYU_PLAYWRIGHT_DIR") if k in os.environ}


@dataclass(frozen=True)
class Step:
    name: str
    command: list
    needs: tuple = ()
    after: tuple = ()


def plan(mode):
    """每个阶段只登记一次。缺少专用环境不妨碍其他独立阶段执行，失败不得由后面的成功覆盖。"""
    def py(name, script, *args, needs=(), after=()):
        return Step(name, [sys.executable, "-B", "backend/local/" + script, *args], needs, after)

    def selected(*groups):
        return mode == "full" or mode in groups

    database = ("jdk", "docker", "clam")
    browser = database + ("firefox",)
    model = database + ("model",)
    if selected("quick", "observer"):
        yield py("contract", "assessment/check_contract.py", needs=("ruby",))
        yield py("architecture", "assessment/check_architecture.py")
    if selected("quick"):
        for name, file, needs in (
                ("security", "test_security_check", ()), ("runner", "test_verify", ()), ("scope", "test_scope", ()),
                ("observer", "assessment/test_observer", ("node",)), ("guards", "assessment/test_contract_guards", ("ruby",)),
                ("antivirus", "antivirus/test_runtime", ()), ("online", "recovery/test_online", ()),
                ("ledger", "assessment/test_remediation", ())):
            yield py("unittest-" + name, file + ".py", needs=needs)
        yield Step("light-java", ["mvn", "-B", "-ntp", "-DargLine=-Djava.awt.headless=true",
                                  "-Dtest=" + ",".join(LIGHT), "test"], ("jdk",))
    if selected("quick", "browser", "knowledge", "model", "observer"):
        yield Step("build", ["npm", "--prefix", "frontend", "run", "build"], ("node",))
    if selected("backend"):
        yield py("clamav", "antivirus/runtime.py", "verify", needs=("docker", "clam"))
        yield py("backend", "security_check.py", "--json", needs=database)
        yield py("scan-examples", "assessment/scan_examples.py", needs=database)
        yield py("scan-transport", "assessment/scan_transport.py", needs=database)
        yield py("examples", "assessment/run_examples.py", needs=database + ("ruby",))
        yield py("privacy", "privacy/drill.py")
        yield py("operations", "privacy/test_operations.py")
    if selected("browser"):
        for name in ("file-workspace", "sharing-knowledge", "workspace-boundaries", "role-workspaces",
                     "homepage", "upload-classification", "xlsx-comparison"):
            yield Step("mock-" + name, ["node", "frontend/local/verify-" + name + ".mjs"],
                       ("firefox",), ("build",))
        yield py("workspace", "workspace_check.py", "--browser", "firefox", needs=browser, after=("build",))
    if selected("knowledge"):
        yield py("catalog", "workspace_check.py", "--catalog", needs=browser, after=("build",))
    if selected("model"):
        yield py("model", "security_check.py", "--json", "--with-model", needs=model)
        yield py("classification", "workspace_check.py", "--classification", needs=browser + ("model",), after=("build",))
        yield py("flow", "assessment/flow.py", "--discard-images", needs=browser + ("model",), after=("build",))
    if selected("recovery"):
        yield py("restore", "recovery/drill.py", needs=database)
        yield py("online", "recovery/online.py", needs=database)
        yield py("journey", "recovery/journey.py", needs=model)
    if selected("observer"):
        yield py("observer", "assessment/observe_controls.py", needs=browser + ("ruby",), after=("build", "contract"))


def run(command, cwd=ROOT):
    # 不透传 Spring、数据库、模型或 Node 的注入选项。父进程不强杀有资源清理职责的子进程。
    return subprocess.run(command, cwd=cwd, env=ENV, capture_output=True)


def available(key):
    """只探测本次需要的依赖。既不自动下载浏览器，也不自动启动或更新检测引擎。"""
    try:
        if key == "jdk":
            java = run(["mvn", "-version"])
            return java.returncode == 0 and b"Java version: 21." in java.stdout
        if key == "ruby":
            return run(["ruby", "-ryaml", "-rjson", "-e", "exit 0"]).returncode == 0
        if key == "node":
            return (ROOT / "frontend/node_modules/.bin/vue-tsc").is_file() and run(["npm", "-v"]).returncode == 0
        if key == "docker":
            return (run(["docker", "compose", "version"]).returncode == 0 and
                    run(["docker", "image", "inspect", "mysql:8.4.13.1", "--format", "{{.Id}}"]).returncode == 0)
        if key == "clam":
            return run([sys.executable, "-IB", "backend/local/antivirus/runtime.py", "status"]).returncode == 0
        if key == "model":
            directory = ROOT / "backend/.local/classification/miyu-zh-v1"
            return (sys.platform == "darwin" and (directory / "model.mlmodelc").is_dir()
                    and os.access(directory / "miyu-classifier", os.X_OK))
        if key == "firefox":
            base = Path(ENV.get("MIYU_PLAYWRIGHT_DIR", ""))
            return base.is_absolute() and run(["node", "-e",
                "const p=require(process.argv[1]+'/node_modules/playwright');"
                "require('node:fs').accessSync(p.firefox.executablePath(),1)", str(base)]).returncode == 0
    except OSError:
        return False
    return False


def require(condition):
    if not condition:
        raise ValueError("incomplete")


def light_java(command, resolve):
    """只复制构建所需文件。即使 CI 允许获取 Maven 依赖，也不载入日常配置或运行数据库套件。"""
    with tempfile.TemporaryDirectory(prefix="miyu-light-") as temp:
        build = Path(temp)
        shutil.copy2(ROOT / "backend/pom.xml", build)
        shutil.copytree(ROOT / "backend/src", build / "src")
        result = run(command if resolve else [*command[:1], "-o", *command[1:]], build)
        if result.returncode:
            if b"offline mode" in result.stdout:
                raise FileNotFoundError("cache")
            raise ValueError("maven")
        suites = [read_suite(p, False) for p in (build / "target/surefire-reports").glob("TEST-*.xml")]
        counts = {name: total for name, total, _ in suites}
        require(len(suites) == len(LIGHT) and counts.keys() == set(LIGHT))
        require(any("IntervalCoverageTest.exhaustiveHistoriesMatchPointwiseReference" in m for _, _, m in suites))
        return {"suites": counts, "tests": sum(counts.values())}


# 受控浏览器套件使用现有脚本的分段完成标记。只认本文列出的成功段落，不能靠“未通过”中的两个字放行。
MARKERS = {
    "mock-file-workspace": ("通过多选预检、", "通过提醒摘要、", "通过文件详情的原件缺失、",
                            "通过文件及本人申请第 21 项、", "Firefox 站点原生 200%"),
    "mock-sharing-knowledge": ("分享控件通过：", "校园告知与文本展示通过。", "校园问答本地替身通过：", "管理控件通过："),
    "mock-workspace-boundaries": ("受控 Firefox 回归通过：",),
    "mock-role-workspaces": ("HTTP 五岗位预览、图表切换和健康检查通过",),
    "mock-homepage": ("首页受控 Firefox 验收通过，",),
    "mock-xlsx-comparison": ("Firefox 表格核对通过。",),
}


def status_sample(*groups):
    """只合并观察器与补充用例已按契约过滤的操作名及状态，未知路径不计作任何操作的拒绝。"""
    sample = {}
    for group in groups:
        for operation, counts in group.items():
            if operation == "OTHER":
                continue
            require(re.fullmatch("[a-zA-Z][a-zA-Z0-9]+", operation) and counts)
            target = sample.setdefault(operation, {})
            for status, count in counts.items():
                require(re.fullmatch("[245][0-9]{2}", status) and type(count) is int and count > 0)
                target[status] = target.get(status, 0) + count
    return sample


def classification_sample(journey):
    """取同文件演练实测的 HTTPS 结果。服务可用 HTTP 200 表示推理不可用，故须复核业务状态。"""
    model = journey["classification"]
    require(model["source"] == "LOCAL_MODEL" and model["status"] == "AVAILABLE" and
            model["suggestedSecurityLevel"] in ("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"))
    result = {}
    # JourneyExchange.get 记录通用成功，post 还会把响应体中的业务状态写入调用明细。
    for action, method, outcome, operation in (
            ("LOAD_FIXTURE", "GET", "SUCCESS", "loadLocalClassificationFixture"),
            ("CLASSIFICATION_SUGGESTION", "POST", "AVAILABLE", "suggestFileClassification")):
        calls = [c for step in journey["steps"] for c in step["calls"] if c["operation"] == action]
        require(len(calls) == 1)
        call = calls[0]
        require(call["method"] == method and call.get("tls") == "TLSv1.3" and
                call["business"] == outcome and call["http"] == 200)
        result[operation] = {str(call["http"]): 1}
    return result


def operation_coverage(routes, *samples):
    """逐项对照已实现的操作。只有同一操作分别出现成功与拒绝才合格，5xx 不算拒绝。"""
    combined = status_sample(*samples)
    require(routes and set(combined) == set(routes))
    both = sum({"2", "4"} <= {status[0] for status in counts} for counts in combined.values())
    require(both == len(routes))
    return {"implemented": len(routes), "both": both}


def proof(name, result):
    """每一步先检查退出码，再校验它的成功证据。原始请求、XML、截图、构建日志一律不回显。"""
    if name.startswith("unittest-"):
        match = re.search(rb"Ran ([1-9][0-9]*) tests? in .+\n\s*OK\s*$", result.stderr)
        require(match)
        return {"tests": int(match[1])}
    if name == "build":
        dist = ROOT / "frontend/dist"
        bundle = re.search(r'src="/(assets/index-[\w-]+\.js)"', (dist / "index.html").read_text())[1]
        require(b"vue-tsc --noEmit" in result.stdout and bundle.encode() in result.stdout)
        return {"bundle": bundle, "sha256": hashlib.sha256((dist / bundle).read_bytes()).hexdigest()}
    if name in ("workspace", "classification", "catalog"):
        phases = ["catalog", "knowledge"] if name == "catalog" else ["prepare", "verify"]
        prefix = "校园目录通过 " if name == "catalog" else "工作台演练通过 "
        require(result.stdout.decode().splitlines() == [prefix + phase for phase in phases])
        return {"phases": phases}
    if name == "restore":
        require("恢复演练通过，临时实例和文件已回收。" in result.stdout.decode())
        return {"cleaned": True}
    if name in MARKERS:
        lines = result.stdout.decode().splitlines()
        require(all(sum(line.startswith(marker) for line in lines) == 1 for marker in MARKERS[name]))
        if name == "mock-role-workspaces":
            require(sum(line.endswith("个可见入口，布局和导航通过") for line in lines) == 5)
        return {"controlled": True, "markers": len(MARKERS[name]) + (5 if name == "mock-role-workspaces" else 0)}
    obj = json.loads(result.stdout)
    if name == "contract":
        require(obj["controllerPaths"] == obj["implemented"] > 0 and obj["implemented"] + obj["planned"] == obj["total"])
        return {k: obj[k] for k in ("version", "total", "implemented", "planned", "refs", "summarySchema")}
    if name == "architecture":
        counts = {k: obj[k] for k in ("permissionEntries", "serviceMethods", "javaSources")}
        require(all(type(n) is int and n > 0 for n in counts.values()))
        return counts
    if name == "mock-upload-classification":
        require(obj["total"] == obj["passed"] > 0 and obj["failed"] == obj["skipped"] == obj["notRun"] == 0)
        return {"controlled": True, "tests": obj["passed"]}
    if name == "clamav":
        require(obj["syntheticOnly"] and len(obj["checks"]) == 4 and
                {c["sample"]: c["result"] for c in obj["checks"]} ==
                {"text": "OK", "upload_limit": "OK", "eicar": "FOUND", "eicar_zip": "FOUND"})
        return {"checks": len(obj["checks"]), "daily": obj["databases"]["daily"]["version"]}
    if name == "privacy":
        require(obj["passed"] and obj["tests"] > 0)
        return {"tests": obj["tests"]}
    if name == "operations":
        require(obj["ok"] and obj["passed"] == obj["total"] > 0)
        return {"tests": obj["total"]}
    require(obj["backendSha256"] == fingerprint(ROOT / "backend"))
    if name in ("backend", "model"):
        require(("classifierSha256" in obj) == (name == "model"))
        summary = {"mysql": obj["mysql"], "apiEventsByStatus": obj["apiEventsByStatus"]}
        for part in ("regression", "https"):
            suite = obj[part]
            required = functional_checks(suite["methods"], part == "https")
            require(suite["functionalChecks"] == required and not any(suite[k] for k in ("failures", "errors", "skipped"))
                    and suite["tests"] == sum(suite["suites"].values()) == sum(suite["methods"].values()))
            # 仅记录已登记的方法和次数，避免把参数、请求原文或异常消息写进摘要。
            calls = {method: suite["methods"][method] for group in required.values() for method in group}
            summary[part] = {"tests": suite["tests"], "requiredMethods": len(calls), "requiredRuns": sum(calls.values()),
                             "failures": 0, "errors": 0, "skipped": 0, "executed": calls}
        return summary
    if name in ("scan-examples", "scan-transport", "examples"):
        expected = {"scan-examples": 2, "scan-transport": 1, "examples": 6}[name]
        require(obj["cleanupVerified"] and len(set(obj["methods"])) == len(obj["methods"]) == expected)
        if name == "examples":
            require(obj["tests"] == expected and obj["failures"] == obj["errors"] == obj["skipped"] == 0)
            sample = status_sample(obj["counts"])
            require({"403", "410"} <= sample["redeemShareLink"].keys())
            return {"methods": expected, "cleaned": True, "operations": sample}
        return {"methods": len(obj["methods"]), "cleaned": True}
    if name == "observer":
        require([x["name"] for x in obj["runs"]] == ["mvc", "workspace", "catalog"] and obj["temporaryCopyRemoved"])
        states = obj["runs"][0]["counts"]["ContentSecurityTests"]["getFileAccessSummary"]
        require(states.get("200", 0) >= 3 and states.get("400", 0) >= 2 and
                all(states.get(k, 0) > 0 for k in ("401", "403", "404")))
        sample = status_sample(*(group for phase in obj["runs"] for group in phase["counts"].values()))
        return {"accessSummary": states, "playwright": obj["playwright"], "cleaned": True, "operations": sample}
    if name == "flow":
        require(obj["passedPhases"] == ["prepare", "verify"] and obj["pageErrorsAndServerErrors"] == 0)
        require(len(obj["logout"]) == 5 and len({r["role"] for r in obj["logout"]}) == 5 and
                all(r["status"] == 204 and r["cookieRemoved"] and r["backShowsLogin"] and r["reloadShowsLogin"]
                    for r in obj["logout"]))
        require([r["permissions"] for r in obj["approvals"]] == [["VIEW"], ["DOWNLOAD"]] and
                all(r["requested"] == 201 and r["approved"] == 200 for r in obj["approvals"]))
        require([r["permissions"] for r in obj["revocations"]] == [["DOWNLOAD"], ["VIEW"]] and
                all(r["matchedApproval"] and r["status"] == 204 for r in obj["revocations"]))
        require(obj["audit"]["approved"] == 2 and obj["audit"]["total"] > 0)
        return {"logout": 5, "audit": obj["audit"]["total"], "approvals": len(obj["approvals"])}
    if name == "journey":
        require(obj["completed"] and obj["cleanupVerified"] and obj["totals"]["passed"] == 26)
        return {"steps": 26, "routes": len(obj["routes"]), "audit": obj["recovery"]["totalEvents"],
                "cleaned": True, "operations": classification_sample(obj)}
    if name == "online":
        require(obj["cleaned"] and obj["revokedDownload"] == "403 ACL_REVOKED")
        return {k: obj[k] for k in ("restoredVersions", "historicalEvents", "excludedLaterVersions", "revokedDownload")}
    raise ValueError("unknown")


def execute(step, previous, ready, resolve):
    row = {"name": step.name}
    if any(previous.get(k) != "passed" for k in step.after):
        return dict(row, status="skipped", reason="prerequisite")
    missing = [k for k in step.needs if not ready[k]]
    if missing:
        return dict(row, status="unavailable", missing=missing)
    try:
        if step.name == "light-java":
            info = light_java(step.command, resolve)
        else:
            result = run(step.command)
            if result.returncode:
                return dict(row, status="failed", exitCode=result.returncode)
            info = proof(step.name, result)
        return dict(row, status="passed", evidence=info)
    except FileNotFoundError:
        return dict(row, status="unavailable", reason="missing-file-or-cache")
    except (OSError, RuntimeError, AttributeError, TypeError, ValueError, KeyError, IndexError, subprocess.SubprocessError):
        return dict(row, status="failed", reason="invalid-evidence-or-execution")


def exit_code(statuses):
    if statuses and set(statuses) == {"passed"}:
        return 0
    return 2 if "unavailable" in statuses and "failed" not in statuses else 1


def input_digest(steps):
    """覆盖入口、测试脚本、前端和契约。只读固定工程路径，避开私有目录及历史批次。"""
    paths = {"verify.sh", "backend/local/verify.py", "docs/api-contract.md", "docs/openapi.yaml",
             "frontend/index.html", "frontend/package-lock.json", "frontend/package.json",
             "frontend/tsconfig.json", "frontend/vite.config.ts", "backend/local/security_check.py",
             "backend/local/recovery/drill.py", "backend/local/workspace_check.py",
             "backend/local/assessment/browser_flow.mjs", "backend/local/assessment/observe_controls.py",
             "backend/local/assessment/ControlExamples.java", "backend/local/assessment/ScanExamples.java",
             "backend/local/assessment/ScanTransport.java", "backend/local/assessment/check_contract.py",
             "backend/local/assessment/check_architecture.py", "backend/local/check_scope.py",
             "backend/local/recovery/OnlineRecoveryDrill.java", "backend/local/recovery/SnapshotCipher.java",
             "backend/local/antivirus/runtime.py", "backend/local/antivirus/gateway.pl",
             "backend/local/antivirus/clamd.conf", "backend/local/mysql/compose.yaml", "backend/local/mysql/up.sh",
             "backend/local/mysql/init-users.sh", "backend/local/https/prepare.sh",
             "backend/local/assessment/ledger.json", "backend/local/assessment/remediation.py",
             "backend/local/privacy/operations.py", "backend/local/recovery/online.py"}
    paths.update(arg for s in steps for arg in s.command if arg.startswith("backend/local/"))
    for directory in ("frontend/src", "frontend/local"):
        paths.update(p.relative_to(ROOT).as_posix() for p in (ROOT / directory).rglob("*")
                     if p.name != "archive-island.webp" and p.is_file() and p.suffix in {".vue", ".css", ".ts", ".mjs", ".svg", ".webp"})
    digest = hashlib.sha256()
    for name in sorted(paths):
        file = ROOT / name
        require(file.is_file() and not file.is_symlink())
        digest.update(name.encode() + b"\0" + hashlib.sha256(file.read_bytes()).digest())
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=MODES)
    parser.add_argument("--resolve", action="store_true", help="只允许轻量 Maven 检查解析依赖，默认离线")
    parser.add_argument("--jobs", type=int, choices=(1, 2), default=1, help="构建结束后最多并行两组独立检查")
    opts = parser.parse_args()
    steps = list(plan(opts.mode))
    stamp = lambda: datetime.now(timezone.utc).isoformat(timespec="seconds")
    baseline = fingerprint(ROOT / "backend")
    summary = dict(mode=opts.mode, startedAt=stamp(), backendSha256=baseline, python=sys.version.split()[0], steps=[])
    ready = {key: available(key) for key in sorted({item for s in steps for item in s.needs})}
    previous = {}

    def perform(step):
        print("开始", step.name, file=sys.stderr, flush=True)
        start = time.monotonic()
        row = execute(step, previous, ready, opts.resolve)
        row["seconds"] = round(time.monotonic() - start, 2)
        print(step.name, row["status"], *row.get("missing", []), file=sys.stderr, flush=True)
        return row

    try:
        summary["inputsSha256"] = input_digest(steps)
        # 先完成所有前置检查，包括唯一一次前端构建。其余阶段只读源码和 dist，各自创建、回收隔离实例。
        dependencies = {name for step in steps for name in step.after} | {s.name for s in plan('quick')}
        for step in steps:
            if step.name in dependencies:
                row = perform(step)
                previous[step.name] = row["status"]
                summary["steps"].append(row)
        with ThreadPoolExecutor(max_workers=opts.jobs) as pool:
            summary["steps"].extend(pool.map(perform, [step for step in steps if step.name not in previous]))
        # 完整模式使用当次三个来源。默认观察仍可在没有本机模型时运行，不借历史样本填空。
        if opts.mode == "full" and all(row["status"] == "passed" for row in summary["steps"]):
            try:
                from assessment.observe_controls import operations
                _, routes = operations()
                results = {row["name"]: row["evidence"] for row in summary["steps"]}
                summary["operationCoverage"] = operation_coverage(
                    routes, *(results[name]["operations"] for name in ("observer", "examples", "journey")))
            except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError):
                summary["steps"].append({"name": "operation-coverage", "status": "failed"})
        require(baseline == fingerprint(ROOT / "backend") and summary["inputsSha256"] == input_digest(steps))
    except (OSError, ValueError):
        summary["steps"].append({"name": "source-missing-or-changed", "status": "failed"})
    code = exit_code([row["status"] for row in summary["steps"]])
    summary.update(status=("passed", "failed", "unavailable")[code], completedAt=stamp())
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return code


if __name__ == "__main__":
    os.umask(0o077)
    sys.exit(main())
