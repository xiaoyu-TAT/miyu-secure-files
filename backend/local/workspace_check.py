#!/usr/bin/env python3
"""在本机动态回环端口执行工作台复验。仅使用一次性源码副本、MySQL、浏览器与服务凭据。"""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from security_check import BASE, BACKEND, isolated_mysql, load_selected, run, stage_classifier


def verify(root, measure=False, browser="firefox", catalog=False, classification=False):
    """工作台由两个进程验证重启。目录专项使用独立的合成资料。各项只保留脱敏结果。"""
    build = root / "backend"
    state, certs = root / "db", root / "https"
    frontend = BACKEND.parent / "frontend"
    distribution = Path(os.getenv("MIYU_UI_DIST", frontend / "dist")).resolve()
    playwright = Path(os.environ["MIYU_PLAYWRIGHT_DIR"]).resolve()
    if not (distribution / "index.html").is_file() or not (playwright / "node_modules/playwright").is_dir():
        raise ValueError("请先构建前端并准备本机 Playwright 和所选浏览器")
    build.mkdir()
    shutil.copy(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    with isolated_mysql(state) as (_, port):
        env = dict(BASE, MIYU_TEST_MYSQL="true", MIYU_DB_PORT=port, MIYU_ISOLATED_WORKSPACE="true",
                   MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"), MIYU_MULTIPART_DIRECTORY=str(root / "parts"),
                   MIYU_HTTPS_EVENTS=str(root / "api-events"), MIYU_HTTPS_DIRECTORY=str(certs),
                   MIYU_FRONTEND_DIRECTORY=str(distribution), MIYU_PLAYWRIGHT_DIR=str(playwright),
                   MIYU_BROWSER_ENGINE=browser, MIYU_WORKSPACE_SCRIPT=str(frontend / "local" / "verify-workspace.mjs"),
                   MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"),
                   MIYU_HUTB_AI="false",
                   MIYU_HUTB_CORPUS_ROOT=str(root / "empty"), MIYU_HUTB_FACULTY_INDEX=str(root / "unused.tsv"))
        if os.environ.get("MIYU_BROWSER_EVIDENCE_DIRECTORY"):
            evidence = Path(os.environ["MIYU_BROWSER_EVIDENCE_DIRECTORY"]).resolve()
            if not evidence.is_relative_to((BACKEND.parent / "output/playwright").resolve()):
                raise ValueError("截图只允许写入项目 output/playwright 下的专用目录")
            evidence.mkdir(exist_ok=True, parents=True)
            env["MIYU_BROWSER_EVIDENCE_DIRECTORY"] = str(evidence)
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})
        run([BACKEND / "local/https/prepare.sh"], root, env)
        load_selected(env, certs / "runtime.env", {"MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY"})
        load_selected(env, certs / "demo.env", {"MIYU_DEMO_" + role for role in
                                               ("OWNER", "APPLICANT", "ADMIN", "AUDITOR", "SUPERADMIN")})
        phases = (("prepare", 3600000), ("verify", 400))
        if catalog:
            # 先载入无个人信息的合成资料并检查浏览器，再用同一临时库核对五个岗位和撤权。
            phases = (("catalog", 3600000), ("knowledge", 3600000))
        if classification:
            # 与日常实例分开加载。浏览器只会把合成样例编号发给本轮服务，模型目录不传给浏览器。
            model = stage_classifier(root)
            env.update(MIYU_LOCAL_CLASSIFIER="true", MIYU_CLASSIFICATION_DIRECTORY=str(model.parent),
                       MIYU_WORKSPACE_SCRIPT=str(frontend / "local" / "verify-live-classification.mjs"))
        if measure:
            phases = (("scale", 3600000),)
            env["MIYU_WORKSPACE_SCRIPT"] = str(frontend / "local" / "verify-share-scale.mjs")
        for phase, interval in phases:
            env["MIYU_BROWSER_PHASE"] = phase
            suite = "KnowledgeMenuAcceptance" if phase == "knowledge" else "WorkspaceBrowserDrill"
            # prepare 与 verify 共用测试类。先移除临时目录中的上阶段报告，避免没有生成新结果时误用旧证据。
            reports_dir = build / "target/surefire-reports"
            for previous in reports_dir.glob(f"TEST-*.{suite}.xml"):
                previous.unlink()
            result = subprocess.run(["mvn", "-o", "-B", "-ntp", f"-Dtest={suite}",
                                     "-DargLine=-Djava.awt.headless=true", f"-Dmiyu.integrity.delay-ms={interval}", "test"],
                                    cwd=build, env=env, capture_output=True, timeout=1500 if measure else 260)
            reports = list((build / "target/surefire-reports").glob(f"TEST-*.{suite}.xml"))
            valid = len(reports) == 1 and all(ET.parse(reports[0]).getroot().get(key) == value for key, value in
                                            (("tests","1"), ("skipped","0"), ("errors","0"), ("failures","0")))
            status = re.findall(rb"^WORKSPACE_STATUS ([a-z0-9_ -]{1,100})$", result.stdout, re.MULTILINE)
            if measure:
                # 只取固定的数量与毫秒数。原始接口、凭据和页面不落盘。
                lines = re.findall(rb"^SCALE ((?:[0-9]+ ){4}[0-9]+)$", result.stdout, re.MULTILINE)
                for line in lines:
                    print("样本、查询数、接口中位数、接口 P95、首行中位数（毫秒）", line.decode("ascii"))
                valid = valid and len(lines) == 3
            if result.returncode or not valid:
                code = status[-1].decode("ascii") if status else "service"
                raise RuntimeError(f"工作台验收未通过，阶段 {phase}，步骤 {code}")
            print("校园目录通过" if catalog else "工作台演练通过", phase, flush=True)


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--catalog", action="store_true", help="验证湖南工商大学知识库目录、问答与角色权限，仅使用临时合成资料")
    mode.add_argument("--classification", action="store_true", help="本机模型四个合成样例的真实浏览器上传与确认")
    mode.add_argument("--measure", action="store_true", help="只测合成分享列表查询数及响应时间")
    parser.add_argument("--browser", choices=("firefox", "chromium", "webkit"), default="firefox",
                        help="工作台浏览器引擎，每次均使用独立的临时实例")
    options = parser.parse_args()
    if options.measure and options.browser != "firefox":
        parser.error("计时基线固定为 Firefox，请移除 --browser 参数")
    with tempfile.TemporaryDirectory(prefix="miyu-workspace-") as directory:
        verify(Path(directory), options.measure, options.browser, options.catalog, options.classification)
