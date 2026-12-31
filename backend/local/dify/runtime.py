#!/usr/bin/env python3
"""本机 Dify 编排演示的入口。

serve 在前台看管专用 Compose 项目，退出时回收。verify 另建临时目录和合成回调。
clean 只接管已无看管进程的会话。所有子进程输出由父进程截获，绝不直接转发凭据。
"""
import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time

HERE = Path(__file__).resolve().parent
REPOSITORY = HERE.parents[2]
APP_KEY = "DIFY_APP_KEY"
MARKER = ".miyu-dify-session"
LABEL = "io.miyu.retrieval.session"
STOP = threading.Event()


class SessionError(Exception):
    """只使用不含原始数据的预设消息。"""


def require(ok, message):
    if not ok:
        raise SessionError(message)


def private_file(path, body):
    # 新建并拒绝覆盖。不能沿用其他应用、同名文件或已有符号链接。
    with path.open("xb") as stream:
        stream.write(body)


def check_local():
    """只允许本机 Docker 套接字。不会扫描其他项目，也不会在远程引擎创建服务。"""
    host = os.getenv("DOCKER_HOST", "")
    require(not host or host.startswith("unix://"), "请在本机 Docker 环境运行。")
    result = subprocess.run(["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"],
                            capture_output=True, timeout=12)
    require(result.returncode == 0 and result.stdout.startswith(b"unix://"), "需要本机 Docker Desktop。")


def check_directory(directory):
    """容器参数、状态和应用密钥全部留在权限为 0700 的用户专属目录。"""
    require(directory != REPOSITORY and REPOSITORY not in directory.parents, "运行目录须在项目之外。")
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    info = directory.lstat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == os.getuid() and info.st_mode & 0o077 == 0,
            "请使用当前用户独占的私有目录，权限须为 0700。")


def listen_check(port):
    """绑定失败直接结束，不联系、不关闭占用该端口的已有服务。"""
    try:
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", port))
            return sock.getsockname()[1]
    except OSError:
        raise SessionError("本机编排入口端口不可用，未操作占用端口的服务。") from None


class Session:
    """会话目录及随机项目名同时隔离 Docker 资源和应用密钥。"""

    def __init__(self, home):
        self.home = home
        self.directory = home / MARKER
        self.key = home / APP_KEY
        self.owner = None
        self.nonce = None
        self.port = None

    def lock(self):
        # 锁住专用目录。看管进程仍在运行时，其他 clean 或 serve 进程不能动它。
        self.owner = os.open(self.directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            fcntl.flock(self.owner, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            os.close(self.owner)
            self.owner = None
            raise SessionError("演示仍在运行，请在启动窗口按 Control-C 正常停止。") from None

    @property
    def project(self):
        return "miyu_dify_" + self.nonce

    def docker(self, *args, timeout=45, body=None):
        # 不读项目 .env，也不向 Compose 注入主工作区的凭据和代理设置。
        env = {k: os.environ[k] for k in ("PATH", "HOME", "DOCKER_HOST", "DOCKER_CONTEXT", "TMPDIR")
               if k in os.environ}
        env.update(MIYU_SESSION=self.nonce, MIYU_SESSION_DIR=str(self.directory), MIYU_DIFY_PORT=str(self.port))
        return subprocess.run(["docker", *args], cwd=self.directory, env=env, input=body,
                              capture_output=True, timeout=timeout)

    def compose(self, *args, timeout=45, body=None):
        return self.docker("compose", "--ansi", "never", "--project-name", self.project,
                           "--file", str(HERE / "compose.yaml"), "--env-file", str(self.directory / "empty.env"),
                           *args, timeout=timeout, body=body)

    def owned(self, must_be_empty=False):
        """核对本轮随机项目的会话标签，返回是否仍有资源。标签冲突或查询失败时绝不当作已清空。"""
        found = False
        for kind in ("container", "network"):
            opts = ["--all"] if kind == "container" else []
            result = self.docker(kind, "ls", *opts, "--filter", "label=com.docker.compose.project=" + self.project,
                                 "--format", 'marker={{.Label "' + LABEL + '"}}')
            require(result.returncode == 0, "无法核对本轮 Docker 资源。")
            expected = ("marker=" + self.nonce).encode()
            rows = result.stdout.splitlines()
            require(all(not must_be_empty and line == expected for line in rows),
                    "本轮资源未清空或标记不匹配，已停止。")
            found = found or bool(rows)
        return found

    def create(self, port):
        require(not os.path.lexists(self.directory) and not os.path.lexists(self.key),
                "此目录已有编排会话或应用密钥，未覆盖。请先正常停止，或另选私有目录。")
        self.port = listen_check(port)
        self.nonce = secrets.token_hex(12)
        self.directory.mkdir(mode=0o700)
        self.lock()
        try:
            private_file(self.directory / "state", json.dumps([self.nonce, self.port]).encode())
            private_file(self.directory / "empty.env", b"")
            for service in ("db", "cache", "session"):
                private_file(self.directory / service, secrets.token_hex(32).encode())
            self.owned(must_be_empty=True)
        except BaseException:
            self.delete_local()
            raise

    def launch(self):
        result = self.compose("up", "-d", "--no-build", "--pull", "never", "--wait",
                              "--wait-timeout", "200", timeout=240)
        if result.returncode:
            # 只展示固定服务名、运行状态和退出码，避免打印 Compose 配置或应用日志。
            states = self.compose("ps", "--all", "--format", "{{.Service}} {{.State}} {{.Health}} {{.ExitCode}}")
            lines = [row for row in states.stdout.decode(errors="ignore").splitlines()
                     if re.fullmatch(r"(database|cache|api|relay) [a-z ]+ \d+", row)]
            raise SessionError("启动失败，请检查 Docker 资源、本地镜像与端口。" + " ".join(lines))
        self.owned()
        reply = self.compose("exec", "-T", "--user", "dify", "api", "python", "-IB", "-c",
                             (HERE / "bootstrap.py").read_text(encoding="utf-8"),
                             body=(HERE / "selection.yml").read_bytes(), timeout=110)
        if reply.returncode or not re.fullmatch(rb"app-[A-Za-z0-9_-]{24,64}", reply.stdout):
            marker = reply.stderr.strip()
            stage = (marker.decode("ascii") if re.fullmatch(
                rb"(setup|login|import|publish|token|bootstrap)( [0-9]{3})?", marker) else "bootstrap")
            raise SessionError("工作流初始化失败，阶段 " + stage)
        # 在同一文件系统上用硬链接进行无覆盖发布。清理仅移除本轮创建且未被另行修改的文件。
        staged = self.directory / "published"
        private_file(staged, reply.stdout)
        private_file(self.directory / "stamp", str(staged.stat().st_mtime_ns).encode())
        os.link(staged, self.key, follow_symlinks=False)

    def resume_cleanup(self):
        """异常退出后的手动回收。严格验证状态格式和目录归属，不猜测任何项目名。"""
        check_directory(self.directory)
        self.lock()
        state = self.directory / "state"
        # 上一次可能在移除最后一份状态文件后、移除空目录前中断。此处仅接受上锁的专用空目录，
        # 不能猜测 Docker 项目、删除其他文件或依据同名文件认定应用密钥属于本轮。
        if not any(self.directory.iterdir()):
            self.remove_empty_directory()
            return False
        require(not state.is_symlink() and state.is_file(), "找不到有效会话状态。")
        nonce, port = json.loads(state.read_bytes())
        require(isinstance(nonce, str) and re.fullmatch("[0-9a-f]{24}", nonce)
                and type(port) is int and 1024 <= port <= 65535, "会话标记无效。")
        self.nonce, self.port = nonce, port
        self.close()
        return True

    def check_locked_directory(self):
        """进程锁属于打开的目录。若有人另换了同名目录，不在新目录中执行清理。"""
        require(self.owner is not None and os.path.samestat(os.fstat(self.owner), self.directory.lstat()),
                "本轮专用目录已改变，未清理替换后的目录。")

    def remove_empty_directory(self):
        self.check_locked_directory()
        self.directory.rmdir()
        os.close(self.owner)
        self.owner = None

    def delete_local(self):
        self.check_locked_directory()
        staged, stamp = self.directory / "published", self.directory / "stamp"
        if (not self.key.is_symlink() and self.key.is_file() and not staged.is_symlink() and staged.is_file()
                and not stamp.is_symlink() and stamp.is_file() and self.key.samefile(staged)
                and str(staged.stat().st_mtime_ns) == stamp.read_text(encoding="ascii")):
            self.key.unlink()
        # 先回收本次凭据，不因目录里多出无关文件而继续保留密钥。最后才删除会话状态，
        # 这样用户移开额外文件后，clean 仍可核对原项目，且不会覆盖、删除或打印额外文件。
        for name in ("published", "stamp", "db", "cache", "session", "empty.env"):
            (self.directory / name).unlink(missing_ok=True)
        state = self.directory / "state"
        require(all(item == state for item in self.directory.iterdir()),
                "专用会话目录内有额外文件，已保留。请移开额外文件，保留 state，再对同一目录运行 clean。")
        state.unlink(missing_ok=True)
        self.remove_empty_directory()

    def close(self):
        self.check_locked_directory()
        # 如果前一轮已经确认没有容器和网络，后续只需清理本地状态。
        # 此时 Compose 所需的临时配置可能已移除，不能再次依赖这些文件来恢复。
        if self.owned():
            result = self.compose("down", "--volumes", "--timeout", "10", timeout=90)
            require(result.returncode == 0, "本次回收未完成，请恢复 Docker 后对同一目录运行 clean。")
        self.owned(must_be_empty=True)
        self.delete_local()


def run(home, port, verify):
    check_directory(home)
    session = Session(home)
    session.create(port)
    started = time.monotonic()
    try:
        session.launch()
        if verify:
            # -I 模式不读取 PYTHONPATH。这里只装载同目录的固定测试文件。
            import runpy
            runpy.run_path(str(HERE / "verify.py"))["verify"](session, require)
        else:
            print(f"Dify 已就绪，入口 http://127.0.0.1:{session.port}/v1/workflows/run 。"
                  "按 Control-C 停止，最迟三小时后自动回收。", flush=True)
            while not STOP.wait(15) and time.monotonic() - started < 10800:
                states = session.compose("ps", "--services", "--status", "running")
                require(states.returncode == 0 and set(states.stdout.split()) == {b"database", b"cache", b"api", b"relay"},
                        "编排容器状态变化，已转入清理。")
    finally:
        session.close()
        print("已核对本次编排容器、网络及专用临时文件的回收结果。", flush=True)


def main():
    parser = argparse.ArgumentParser(description="独立、短时的密屿 Dify 问答编排")
    parser.add_argument("action", choices=["serve", "verify", "clean"])
    parser.add_argument("--home", type=Path, default=Path.home() / ".config/miyu/enterprise")
    parser.add_argument("--port", type=int, default=18981)
    args = parser.parse_args()
    os.umask(0o077)
    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(sig, lambda *_: STOP.set())
    check_local()
    if args.action == "verify":
        # 只在新的专属目录中演练，绝不读取 --home 下的实际应用凭据。
        directory = Path(tempfile.mkdtemp(prefix="miyu-dify-verify-")).resolve()
        try:
            run(directory, 0, True)
        finally:
            if not any(directory.iterdir()):
                directory.rmdir()
            else:
                print("如需继续清理，请对本次临时目录执行 clean --home", directory, file=sys.stderr)
        return
    home = args.home.expanduser()
    require(not home.is_symlink(), "不能以符号链接作为凭据目录。")
    home = home.resolve()
    if args.action == "clean":
        require((home / MARKER).is_dir(), "未找到待清理的专用会话。")
        check_directory(home)
        if Session(home).resume_cleanup():
            print("本次编排已回收。")
        else:
            print("仅移除空的专用会话目录。没有会话状态，未操作任何 Docker 资源或应用凭据。")
    else:
        require(1024 <= args.port <= 65535, "请输入可用的非特权端口。")
        run(home, args.port, False)


if __name__ == "__main__":
    try:
        main()
    except SessionError as error:
        sys.exit(str(error))
    except Exception:
        sys.exit("本次操作未完成，请检查专用目录、Docker 环境和运行状态。")
