#!/usr/bin/env python3
"""为本人手工复核提供一次性工作台。默认前台运行，--check 只核对启动和清理。

执行前先构建前端，按需准备本机合成分类器。本工具复用隔离 MySQL、HTTPS 和正式 JAR 启动器。
不读写日常账号、日常文件或校园资料。停止后本轮申请、邀请、原件和凭据都会随临时实例销毁。
"""
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time

from recovery.drill import BACKEND, BASE, isolated_mysql, run
from recovery.journey import check_cleanup, database_identity
from security_check import fingerprint, load_selected, stage_classifier


def temporary_port():
    """请操作系统选择回环端口。分配后若有竞争，由服务绑定和本轮 CA 验证共同保证失败即退出。"""
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def stop_server(child):
    """只终止当前启动器创建的进程。必须先停写，再销毁本次数据库和临时存储。"""
    if child.poll() is None:
        child.terminate()
        try:
            child.wait(timeout=20)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait(timeout=10)


def serve(root, build, port, env, verify_only):
    """运行已构建的 JAR，确保 CA、主机名、健康状态和首页均通过后再交给操作者。"""
    endpoint = f"https://localhost:{port}/"
    certs = root / "https"
    jar = next((build / "target").glob("miyu-backend-*.jar"))
    child = subprocess.Popen(["/bin/bash", str(BACKEND / "local/run-jar.sh"), str(jar)],
                             cwd=root, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             start_new_session=True)
    try:
        def get(path):
            return run(["curl", "--disable", "--silent", "--fail", "--noproxy", "*", "--max-time", "3",
                        "--cacert", certs / "ca.pem", endpoint + path], root, BASE)

        deadline = time.monotonic() + 90
        while child.poll() is None and time.monotonic() < deadline:
            try:
                if json.loads(get("actuator/health")) == {"status": "UP"} and b"index-" in get(""):
                    break
            except subprocess.CalledProcessError:
                # 启动期间端口尚未绑定，不能改用跳过证书检查的请求。
                pass
            time.sleep(0.5)
        else:
            raise RuntimeError("startup")
        if not verify_only:
            print("隔离工作台已就绪。仅用于合成演示，关闭后清理本轮数据。", flush=True)
            print(endpoint)
            print("本次公开 CA 证书", certs / "ca.pem")
            print("临时账号口令只在本机查看", certs / "demo.env")
            print("请在临时浏览器配置中核对本轮 CA，勿录制口令或链接。关闭页面后按 Ctrl+C 回收。", flush=True)
            try:
                child.wait()
            except KeyboardInterrupt:
                return
            raise RuntimeError("unexpected_exit")
    finally:
        stop_server(child)


def session(root, verify_only):
    """独立的源码副本、端口和数据库。只传给后端所需字段，不继承命令行中的业务配置。"""
    dist = BACKEND.parent / "frontend/dist"
    if not (dist / "index.html").is_file():
        raise RuntimeError("build_frontend")
    build = root / "backend"
    build.mkdir()
    shutil.copyfile(BACKEND / "pom.xml", build / "pom.xml")
    shutil.copytree(BACKEND / "src", build / "src")
    shutil.copytree(dist, root / "dist")
    # 默认构建也执行启动测试。模型与真实数据库专项使用独立的 security_check.py。
    run(["mvn", "-o", "-B", "-ntp", "package"], build, BASE)
    state = root / "state"
    certs = root / "https"
    web = temporary_port()
    if web in (8443, 13306):
        raise RuntimeError("reserved_port")
    env = dict(BASE, MIYU_LOCAL_STATE_DIRECTORY=str(state), MIYU_HTTPS_PORT=str(web),
               MIYU_FRONTEND_DIRECTORY=str(root / "dist"), MIYU_HTTPS_DIRECTORY=str(certs),
               MIYU_MULTIPART_DIRECTORY=str(root / "parts"), MIYU_FILE_STORAGE_DIRECTORY=str(root / "files"),
               MIYU_HUTB_CORPUS_ROOT=str(root / "empty"), MIYU_HUTB_FACULTY_INDEX=str(root / "unused.tsv"),
               MIYU_HUTB_AI="false", MIYU_KNOWLEDGE_SEMANTIC="false",
               MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"), MIYU_DEMO_ENABLED="true",
               SPRING_PROFILES_ACTIVE="mysql,https")
    (root / "empty").mkdir()
    model = BACKEND / ".local/classification/miyu-zh-v1"
    enabled = sys.platform == "darwin" and os.access(model / "miyu-classifier", os.X_OK) and (model / "model.mlmodelc").is_dir()
    if enabled:
        env.update(MIYU_LOCAL_CLASSIFIER="true", MIYU_CLASSIFICATION_DIRECTORY=str(stage_classifier(root).parent))
    with isolated_mysql(state) as (mysql, db_port):
        _, project = database_identity(root, mysql)
        env["MIYU_DB_PORT"] = db_port
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})
        run([BACKEND / "local/https/prepare.sh"], root, env)
        load_selected(env, certs / "runtime.env", {"MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY"})
        load_selected(env, certs / "demo.env", {"MIYU_DEMO_" + name for name in
                                               ("OWNER", "APPLICANT", "ADMIN", "AUDITOR", "SUPERADMIN")})
        if not verify_only:
            print("本机分级使用内置合成 TXT。" if enabled else "未准备合成模型，请手动分级。")
        serve(root, build, web, env, verify_only)
    check_cleanup(root, project)
    return {"backendSha256": fingerprint(build), "modelConfigured": enabled,
            "trustedLocalCA": True, "health": "UP", "homepage": 200}


def interrupted(*_):
    """正常关闭终端时也让 finally 有机会停止应用并回收本轮容器。"""
    raise KeyboardInterrupt


def main():
    if sys.argv[1:] not in ([], ["--check"]):
        sys.exit("用法 python3 -B backend/local/demo_session.py [--check]")
    verify_only = bool(sys.argv[1:])
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGHUP, interrupted)
    t0 = time.monotonic()
    started = datetime.now(timezone.utc).isoformat(timespec="seconds")
    try:
        if sys.platform == "darwin":
            BASE["JAVA_HOME"] = run(["/usr/libexec/java_home", "-v", "21"], "/tmp", BASE).decode().strip()
        # 复用本机检测服务，不把测试数据库或文件目录挂到引擎容器中。
        subprocess.run([sys.executable, "-IB", BACKEND / "local/antivirus/runtime.py", "start"],
                       stdout=subprocess.DEVNULL, check=True)
        if not verify_only:
            print("正在离线构建并准备独立数据库，请保持终端开启。", flush=True)
        with tempfile.TemporaryDirectory(prefix="miyu-demo-") as folder:
            result = session(Path(folder), verify_only)
        if verify_only:
            result.update(start=started, end=datetime.now(timezone.utc).isoformat(timespec="seconds"),
                          durationSeconds=round(time.monotonic() - t0, 3), cleanupVerified=True,
                          total=1, passed=1, failed=0, skipped=0, notRun=0)
            print(json.dumps(result, indent=2))
        else:
            print("本轮应用、数据库容器、测试卷与临时目录已回收。")
    except KeyboardInterrupt:
        sys.exit("已中止本次准备。若 Docker 同时中断，请仅检查本轮隔离资源。")
    except (OSError, RuntimeError, ValueError, StopIteration, subprocess.SubprocessError):
        sys.exit("隔离演示未完整通过。请检查前端构建、JDK 21、Maven 缓存、Docker、本机检测服务及临时资源状态。")


if __name__ == "__main__":
    main()
