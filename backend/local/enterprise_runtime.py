#!/usr/bin/env python3
"""企业演示前台入口。按实例、存储、可选编排、网关的顺序准备，退出时反向回收本轮进程。"""

from contextlib import contextmanager
import os
from pathlib import Path
import select
import signal
import stat
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import launch
import minio_runtime

stopping = False


def request_stop(*_):
    # 不在信号处理函数中抛异常。若恰逢子进程刚启动，先取得它的句柄再统一收尾。
    global stopping
    stopping = True


def gateway_environment(source):
    """start.sh 已执行原实例选择。保留库不能用临时项目和状态目录的组合绕过，缺标记也不能新建另一库。"""
    local = launch.ROOT / "backend/.local"
    project = source.get("MIYU_COMPOSE_PROJECT")
    state = source.get("MIYU_LOCAL_STATE_DIRECTORY")
    if os.path.lexists(local / "enterprise.primary"):
        if project != "miyu-enterprise" or state != str(local / "enterprise") or source.get("MIYU_DB_PORT") != "15406":
            raise RuntimeError("企业库与运行目录不一致，请核对原实例。")
    elif os.path.lexists(local / "enterprise") or project == "miyu-enterprise":
        raise RuntimeError("企业库选择标记缺失，请核对原实例与备份。")
    elif bool(project) != bool(state) or (state and not Path(state).is_absolute()):
        raise RuntimeError("隔离运行须同时指定项目名和独立的绝对运行目录。")
    if launch.APP_FILE in source:
        raise RuntimeError("一体启动请只指定 MIYU_MINIO_HOME，不能混用其他桶的应用配置。")
    # 不从旧终端继承另一个数据源、外发开关或明文模型凭据。仅存储目录、工具路径供本进程使用。
    excluded = {"SPRING_APPLICATION_JSON", "MIYU_MINIO_HOME", "MIYU_MC_BINARY", "MIYU_MINIO_BINARY",
                "MIYU_ENTERPRISE_AI_HOME", "DEEPSEEK_API_KEY", "SILICONFLOW_API_KEY", "DIFY_APP_KEY",
                "MIYU_ENTERPRISE_DIFY_PID", "MIYU_ENTERPRISE_COORDINATOR_PID",
                "MIYU_TEST_MYSQL"}
    env = {k: v for k, v in source.items() if k not in excluded and not k.startswith(
        ("SPRING_DATASOURCE_", "SPRING_FLYWAY_", "SPRING_CONFIG_", "MIYU_SEARCH_CLOUD", "MIYU_SEARCH_PRIVATE"))}
    # 保留企业实例已由 instance.sh 关闭账号初始化。首次空库才使用企业样例，已有账号不会改名。
    # 企业演示不加载校方知识库。业务文件的检索和外发判断另走独立流程。
    env.update(MIYU_ENTERPRISE_AI="false", MIYU_ENTERPRISE_ACCOUNTS="true",
               MIYU_HUTB_KNOWLEDGE="false", MIYU_HUTB_AI="false")
    return env


def storage(source, env):
    """只从原初始化目录读取。应用配置必须属于该端口与桶，构建完成后 launch.py 还会再次核对。"""
    path = Path(source.get("MIYU_MINIO_HOME", Path.home() / "miyu-minio-demo"))
    if not path.is_absolute() or path.is_symlink():
        raise RuntimeError("请将 MIYU_MINIO_HOME 指向项目外已经初始化的绝对目录。")
    directory = path.resolve()
    settings = minio_runtime.existing(directory)
    app = str(directory / "app.env")
    config = launch.read_settings(app)
    endpoint = f"http://127.0.0.1:{settings['port']}"
    if config["MIYU_MINIO_ENDPOINT"] != endpoint or config["MIYU_MINIO_BUCKET"] != settings["bucket"]:
        raise RuntimeError("存储端口或桶名不一致，请恢复同一批演示配置。")
    env[launch.APP_FILE] = app
    env[launch.STORE_ID] = endpoint + "/" + settings["bucket"]
    return directory, settings


def ai_directory(source):
    """只检查两个文件的归属和权限，不在协调器里读取模型凭据。已有其他编排会话时只走本机检索。"""
    home = Path(source.get("MIYU_ENTERPRISE_AI_HOME", Path.home() / ".config/miyu/enterprise"))
    if (not home.is_absolute() or home.is_symlink() or home.resolve().is_relative_to(launch.ROOT)
            or os.path.lexists(home / "DIFY_APP_KEY") or os.path.lexists(home / ".miyu-dify-session")):
        return None
    folder = home.lstat()
    if not stat.S_ISDIR(folder.st_mode) or folder.st_uid != os.getuid() or stat.S_IMODE(folder.st_mode) != 0o700:
        return None
    for name in ("DEEPSEEK_API_KEY", "SILICONFLOW_API_KEY"):
        item = (home / name).lstat()
        if (not stat.S_ISREG(item.st_mode) or item.st_uid != os.getuid() or item.st_size == 0
                or stat.S_IMODE(item.st_mode) not in (0o400, 0o600)):
            return None
    return home.resolve()


def stop(child, *, orchestration=False, starting=False):
    """仅通知本轮创建的子进程。构建中的后台子命令属于网关进程组，Dify 则自行清理专用 Compose。"""
    if child is None:
        return
    try:
        if child.poll() is None:
            try:
                if orchestration and not starting:
                    child.terminate()
                else:
                    # 建栈中的 compose 可能阻塞等待就绪。此时一并通知这组子命令，
                    # 让 serve 的 finally 有机会立即核对并回收自己的资源。
                    os.killpg(child.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                # 等待网关自行依次关闭 Nginx、Java，或编排进程完成本轮容器、网络和临时文件清理。
                child.wait(timeout=330 if orchestration else 70)
            except subprocess.TimeoutExpired:
                if child.poll() is None:
                    try:
                        os.killpg(child.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    child.wait(timeout=10)
        if orchestration and child.returncode:
            print("本轮编排未正常完成。如保留了会话记录，请按 Dify 指南对同一目录执行 clean。", file=sys.stderr)
    finally:
        if child.stdout:
            child.stdout.close()


def check_storage(process):
    if process.poll() is not None:
        raise RuntimeError("本轮对象存储已退出，工作台已停止。请检查原演示目录和端口。")


@contextmanager
def orchestration(source, env, store):
    """只接受自己启动的 serve 进程发出的就绪通知。端口可达或另一实例遗留的应用密钥均不足以启用。"""
    child = None
    try:
        if source.get("MIYU_ENTERPRISE_AI") == "true":
            try:
                home = ai_directory(source)
                if home is not None:
                    tools = {k: source[k] for k in ("PATH", "HOME", "DOCKER_HOST", "DOCKER_CONTEXT", "TMPDIR")
                             if k in source}
                    print("正在准备本轮问答编排…", flush=True)
                    child = subprocess.Popen([sys.executable, "-IB", HERE / "dify/runtime.py", "serve", "--home", home],
                                             cwd=launch.ROOT, env=tools, start_new_session=True,
                                             stdin=subprocess.DEVNULL, stdout=subprocess.PIPE)
                    # 原脚本只在工作流已发布后打印这条通知。限时等待，不转发任何原始服务应答。
                    deadline = time.monotonic() + 390
                    while not stopping and child.poll() is None and time.monotonic() < deadline:
                        check_storage(store)
                        if select.select([child.stdout], [], [], 0.25)[0]:
                            if os.read(child.stdout.fileno(), 1024).startswith("Dify 已就绪".encode()) and child.poll() is None:
                                # 只有自己创建且通过管道通知就绪的 serve 子进程可以绑定。Java 在可能耗时的
                                # 构建完成后核对父子关系，后续还要逐次核验监护进程。编号本身不授予外发权限。
                                env.update(MIYU_ENTERPRISE_AI="true", MIYU_ENTERPRISE_AI_HOME=str(home),
                                           MIYU_ENTERPRISE_DIFY_PID=str(child.pid),
                                           MIYU_ENTERPRISE_COORDINATOR_PID=str(os.getpid()))
                                print("本轮 Dify 已就绪，最迟三小时后自动回收。", flush=True)
                            break
            except (OSError, ValueError, subprocess.SubprocessError):
                pass  # 可选组件的故障不能阻塞普通文件和审批操作。
            if not stopping and env["MIYU_ENTERPRISE_AI"] != "true":
                print("本轮问答编排不可用，继续使用本机检索。", flush=True)
                stop(child, orchestration=True, starting=True)
                child = None
        yield child
    finally:
        stop(child, orchestration=True, starting=env["MIYU_ENTERPRISE_AI"] != "true")


def main():
    if len(sys.argv) != 1:
        raise RuntimeError("请使用 ./start.sh enterprise。")
    os.umask(0o077)
    for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(sig, request_stop)
    env = gateway_environment(os.environ)
    directory, settings = storage(os.environ, env)
    with minio_runtime.server(directory, settings, cancelled=lambda: stopping) as store:
        launch.configure("gateway", env)
        print("本轮私有存储已就绪。按 Control-C 停止工作台与本轮前台服务。", flush=True)
        with orchestration(os.environ, env, store) as dify:
            if stopping:
                return
            check_storage(store)
            gateway = subprocess.Popen(["/bin/bash", launch.ROOT / "start.sh", "gateway"], cwd=launch.ROOT,
                                       env=env, start_new_session=True, stdin=subprocess.DEVNULL)
            try:
                while not stopping:
                    check_storage(store)
                    if gateway.poll() is not None:
                        if gateway.returncode != 0:
                            raise RuntimeError("工作台未能继续运行，正在回收本轮服务。")
                        break
                    if dify and dify.poll() is not None:
                        # 异常中断可能来不及清理会话、应用凭据和容器。不等工作台停机就告知操作人，
                        # 但不猜测需要删除的文件，仍由原目录的 clean 核对本轮归属。
                        if dify.returncode:
                            print("本轮问答编排异常结束，工作台继续使用本机检索。"
                                  "请按 Dify 指南对同一目录执行 clean，回收本轮会话。", file=sys.stderr, flush=True)
                        else:
                            print("本轮问答编排已结束，工作台继续使用本机检索。", flush=True)
                        dify = None
                    time.sleep(0.25)
            finally:
                stop(gateway)


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as error:
        sys.exit(str(error))
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError):
        if not stopping:
            sys.exit("企业演示启动或关闭失败，请检查本机工具、专用目录和端口。")
