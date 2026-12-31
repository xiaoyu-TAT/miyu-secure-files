#!/usr/bin/env python3
"""企业入口冷启动回归。仅在新建的工程副本、全新临时卷及私有桶运行，不读当前工作台的任何配置。

先关闭编排启动一次，再启用本轮独立的 Dify，核对原卷、同一套合成配置与页面交付。
整个过程不创建文件、不申请外发、不调用模型。机密材料仅由本次启动器写入临时目录。
"""

import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time

ROOT = Path(__file__).resolve().parents[2]
# 只复制运行需要的代码。已有构建、数据库目录、截图、.env 和本机模型都不在此范围内。
FILES = (
    "启动密屿.command", "start.sh", "backend/pom.xml", "frontend/index.html",
    "frontend/package.json", "frontend/package-lock.json", "frontend/vite.config.ts", "frontend/tsconfig.json",
    *("backend/local/" + path for path in (
        "launch.py", "enterprise_runtime.py", "minio_runtime.py", "run-jar.sh", "https/prepare.sh",
        "mysql/instance.sh", "mysql/up.sh", "mysql/init-users.sh", "mysql/compose.yaml",
        "antivirus/runtime.py", "antivirus/clamd.conf", "antivirus/gateway.pl", "nginx/gateway.py",
        "nginx/nginx.conf.template", "dify/runtime.py", "dify/bootstrap.py", "dify/relay.py",
        "dify/compose.yaml", "dify/selection.yml")),
)
MARKERS = {
    "minio": "新原件加密后写入指定的本机 MinIO。",
    "dify": "本轮 Dify 已就绪",
    "ready": "密屿工作台已就绪",
}


def require(ok, step):
    if not ok:
        raise RuntimeError(step)


def stage(root):
    for rel in FILES:
        entry = ROOT / rel
        require(entry.is_file() and entry.resolve() == entry, "检查启动文件")
        target = root / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(entry, target)
    for rel in ("frontend/src", "backend/src"):
        source = ROOT / rel
        require(source.resolve() == source and not any(p.is_symlink() for p in source.rglob("*")), "检查源码目录")
        shutil.copytree(source, root / rel, ignore=shutil.ignore_patterns(".DS_Store", "._*", "__pycache__"))


def ports():
    # 让系统同时分配三个不同回环端口。若释放后遇到其他程序抢占，绝不尝试停止占用进程。
    with socket.socket() as db, socket.socket() as ui, socket.socket() as store:
        for sock in (db, ui, store):
            sock.bind(("127.0.0.1", 0))
        return tuple(sock.getsockname()[1] for sock in (db, ui, store))


def listening(port):
    with socket.socket() as client:
        client.settimeout(0.5)
        return client.connect_ex(("127.0.0.1", port)) == 0


def verify_assets(base, public, certs):
    """使用独立 CA 和默认主机名校验，对照刚编译的 HTML、JS，以及经过 Nginx 的两种响应。"""
    context = ssl.create_default_context(cafile=str(certs / "ca.pem"))

    def fetch(path):
        conn = http.client.HTTPSConnection("localhost", public, context=context, timeout=12)
        try:
            conn.request("GET", path)
            reply = conn.getresponse()
            return reply.status, reply.getheader("X-Miyu-Gateway"), reply.read()
        finally:
            conn.close()

    dist = base / "frontend/dist"
    code, _, index = fetch("/")
    require(code == 200 and index == (dist / "index.html").read_bytes(), "首页")
    match = re.search(rb'src="/assets/([A-Za-z0-9_.-]+\.js)"', index)
    require(match, "入口脚本")
    asset = match[1].decode("ascii")
    code, _, script = fetch("/assets/" + asset)
    require(code == 200 and script == (dist / "assets" / asset).read_bytes(), "前端构建")
    code, gateway, health = fetch("/actuator/health")
    require(code == 200 and gateway == "nginx" and json.loads(health)["status"] == "UP", "网关健康检查")
    code, gateway, guest = fetch("/api/v1/me")
    require(code == 401 and gateway == "nginx" and b"UNAUTHENTICATED" in guest, "访客身份")


def observe(proc, seen, ready):
    """持续排空管道，只识别固定标记。构建、证书和服务输出均不转发或持久化。"""
    for line in proc.stdout:
        # 仅从已知阶段标记区分准备、编译与运行故障，不保留可能带有路径或测试数据的原始异常。
        for code, text in (("后端构建失败", b"BUILD FAILURE"), ("后端构建", "正在构建密屿后端".encode()),
                           ("后端构建通过", b"BUILD SUCCESS"), ("前端依赖", b"npm error"),
                           ("前端类型", b"error TS"), ("存储已准备", "本轮私有存储已就绪".encode())):
            if text in line:
                seen.add(code)
        for key, marker in MARKERS.items():
            if marker.encode() in line:
                seen.add(key)
        if "ready" in seen:
            ready.set()


def check_accounts(run, compose):
    """收到就绪消息后立即核对，禁止用固定等待掩盖初始化尚未完成的情况。"""
    # 新装空库首次显式选择企业入口，不应进入校园模板。两次启动后都查同一临时库。
    # 只在临时容器内给应用账号传合成密码，对父进程只返回计数，不导出账号资料。
    tally = run(*compose, "exec", "-T", "mysql", "sh", "-ec",
                'MYSQL_PWD="$MIYU_DB_APP_PASSWORD" exec mysql --protocol=TCP -h127.0.0.1 '
                '--ssl-mode=REQUIRED --default-character-set=utf8mb4 -umiyu_app -N -B miyu -e "$1"', "check-demo",
                """SELECT (SELECT COUNT(*) FROM accounts), COUNT(*) FROM accounts a
                   JOIN account_roles ar ON a.id=ar.account_id JOIN roles r ON ar.role_id=r.id
                   JOIN departments d ON a.department_id=d.id
                   WHERE a.display_name=r.name AND d.name='密屿示例企业' AND a.status='ACTIVE'
                   AND (a.username, r.id) IN (('owner','EMPLOYEE'), ('applicant','COLLABORATOR'),
                       ('admin','ADMIN'), ('auditor','AUDITOR'), ('superadmin','SUPER_ADMIN'))""")
    require(tally.split() == [b"5", b"5"], "五个企业岗位与账号")


def check_start(base, env, home, public, store, with_dify, run, compose):
    finder = sys.platform == "darwin"
    command = ["/bin/bash", "启动密屿.command", "--no-open"] if finder else ["/bin/bash", "start.sh", "enterprise"]
    # 第一轮直接执行 start.sh，同一套配置重启时在 macOS 额外覆盖 Finder 入口和再次点击。
    if not with_dify:
        command = ["/bin/bash", "start.sh", "enterprise"]
    proc = subprocess.Popen(command, cwd=base, env=dict(env, MIYU_ENTERPRISE_AI=str(with_dify).lower()),
                            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            start_new_session=True)
    seen = set()
    ready = threading.Event()
    thread = threading.Thread(target=observe, args=(proc, seen, ready), daemon=True)
    thread.start()
    try:
        deadline = time.monotonic() + 720
        while not ready.wait(0.25) and proc.poll() is None and time.monotonic() < deadline:
            pass
        require(ready.is_set() and proc.poll() is None, "启动就绪 " + "、".join(sorted(seen)))
        require(("dify" in seen) == with_dify and listening(18981) == with_dify
                and (home / "DIFY_APP_KEY").is_file() == with_dify, "编排开关")
        require("minio" in seen and listening(store), "私有桶")
        check_accounts(run, compose)
        verify_assets(base, public, Path(env["MIYU_HTTPS_DIRECTORY"]))
        if finder and with_dify:
            response = run(*command, timeout=20)
            require("密屿工作台已就绪".encode() in response and "正在启动".encode() not in response, "重复打开")
    finally:
        # 退出顺序由入口协调器负责。遇到不可恢复的超时也要保留会话和临时目录供人工回收。
        if proc.poll() is None:
            proc.terminate()
        proc.wait(timeout=435)
        thread.join(timeout=2)
        proc.stdout.close()
        require(not any(map(listening, (public, store, 18981))), "停止工作台")
        if "ready" in seen:
            require(proc.returncode == 0, "正常退出")
        require(not (home / "DIFY_APP_KEY").exists() and not (home / ".miyu-dify-session").exists(), "停止编排")
    return {"dify": with_dify, "asset": True, "guest": 401, "health": "UP", "store": True}


def main():
    os.umask(0o077)
    check_env = {key: os.environ[key] for key in ("HOME", "PATH", "LANG", "JAVA_HOME") if key in os.environ}
    base_run = lambda *args: subprocess.run(args, env=check_env, capture_output=True, check=True, timeout=30).stdout
    require(base_run("docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}")
            .strip().startswith(b"unix://"), "Docker 上下文")
    base_run(sys.executable, "-IB", ROOT / "backend/local/antivirus/runtime.py", "status")
    require(not listening(18981) and not listening(18847), "编排端口已使用")
    directory = Path(tempfile.mkdtemp(prefix="miyu-cold-")).resolve()
    base, state, home = directory / "code", directory / "db", directory / "providers"
    certs = state / "https"
    db, public, store = ports()
    project = "miyu-cold-" + secrets.token_hex(12)
    env = dict(check_env, MIYU_COMPOSE_PROJECT=project, MIYU_LOCAL_STATE_DIRECTORY=str(state), MIYU_DB_PORT=str(db),
               MIYU_HTTPS_PORT=str(public), MIYU_HTTPS_DIRECTORY=str(certs), MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"),
               MIYU_MULTIPART_DIRECTORY=str(state / "parts"), MIYU_MINIO_HOME=str(directory / "store"),
               MIYU_ENTERPRISE_AI_HOME=str(home), MIYU_HUTB_AI="false", MIYU_LOCAL_CLASSIFIER="false",
               MIYU_KNOWLEDGE_SEMANTIC="false", npm_config_offline="true", MAVEN_ARGS="-o")
    compose = ["docker", "compose", "--project-name", project, "--env-file", state / "mysql.env",
               "-f", base / "backend/local/mysql/compose.yaml"]

    def run(*args, timeout=180):
        return subprocess.run(args, cwd=base, env=env, capture_output=True, timeout=timeout, check=True).stdout

    phases = []
    try:
        stage(base)
        home.mkdir(mode=0o700)
        for name in ("DEEPSEEK_API_KEY", "SILICONFLOW_API_KEY"):
            (home / name).write_bytes(secrets.token_hex(24).encode())
        run(sys.executable, "-IB", "backend/local/minio_runtime.py", "init", directory / "store", "--port", str(store))
        old = None
        for with_dify in (False, True):
            phases.append(check_start(base, env, home, public, store, with_dify, run, compose))
            # 只在进程内对照本次配置和卷创建时间，不在验收结果留下任何凭据指纹。
            volume = run("docker", "volume", "inspect", "--format", "{{.CreatedAt}}", project + "_mysql-data")
            now = [volume] + [hashlib.sha256(p.read_bytes()).digest() for p in (
                state / "mysql.env", certs / "runtime.env", certs / "demo.env", certs / "ca.pem",
                directory / "store/app.env", directory / "store/server.json")]
            require(old is None or old == now, "未复用原配置")
            old = now
    finally:
        if (home / ".miyu-dify-session").exists() or listening(public) or listening(store):
            print("本次隔离检查未完成清理，请保留临时目录", directory, file=sys.stderr)
            raise RuntimeError("需核对本轮临时进程")
        if (state / "mysql.env").is_file():
            run(*compose, "down", "--volumes")
            for kind in ("volume", "network", "container"):
                listing = ["docker", kind, "ls", "-q"]
                if kind == "container":
                    listing.append("-a")
                require(not run(*listing, "--filter", "label=com.docker.compose.project=" + project).strip(), "数据库回收")
        shutil.rmtree(directory)
    print(json.dumps(dict(phases=phases, reused=True, enterpriseAccounts=5, cleaned=not directory.exists(),
                          repeatedEntry=sys.platform == "darwin")))


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(2))
    try:
        main()
    except RuntimeError as error:
        sys.exit("企业入口核对失败，步骤为" + str(error))
    except (OSError, KeyError, ValueError, subprocess.SubprocessError):
        sys.exit("企业入口核对未完成，请检查本地工具、离线依赖和临时实例。")
