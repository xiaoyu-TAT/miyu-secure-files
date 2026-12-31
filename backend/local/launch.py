#!/usr/bin/env python3
"""工作台启动边界。start.sh 先调用 check，构建完成后再由 run 交接到网关或直连。

两条路径都复用已选实例。对象存储只接受本机工具生成的独立应用配置。
只在最后一步将五项配置交给应用启动器，不加载管理配置，不把文件当作脚本执行。
"""
import http.client
import os
from pathlib import Path
import re
import stat
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
APP_FILE = "MIYU_MINIO_ENV_FILE"
STORE_ID = "MIYU_ENTERPRISE_STORE_ID"
MAX_BYTES = 1024
FORMAT = {
    "MIYU_STORAGE_PROVIDER": r"minio",
    "MIYU_MINIO_ENDPOINT": r"http://127\.0\.0\.1:[1-9][0-9]{3,4}",
    "MIYU_MINIO_BUCKET": r"miyu-[0-9a-f]{16}",
    "MIYU_MINIO_ACCESS_KEY": r"[A-Za-z0-9_+=/-]{20}",
    "MIYU_MINIO_SECRET_KEY": r"[A-Za-z0-9_+=/-]{40}",
}
INVALID = "请指定项目外由本机工具生成的 app.env 绝对路径，核对文件归属、0600 权限和配置格式。"


def read_private_file(path):
    """从根目录逐层打开，拒绝链接和目录跳转。读取和归属核对使用同一文件描述符。"""
    if path.anchor != "/" or ".." in path.parts or path.name != "app.env" or path.is_relative_to(ROOT):
        raise RuntimeError(INVALID)
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY
    directory = os.open("/", flags)
    try:
        for part in path.parts[1:-1]:
            child = os.open(part, flags, dir_fd=directory)
            os.close(directory)
            directory = child
        parent = os.fstat(directory)
        if parent.st_uid != os.getuid() or parent.st_mode & 0o077:
            raise RuntimeError(INVALID)
        # 以非阻塞方式打开，特殊文件在下面拒绝，不能因误选管道而无限等待。
        descriptor = os.open(path.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
    finally:
        os.close(directory)
    with os.fdopen(descriptor, "rb") as source:
        details = os.fstat(descriptor)
        if (not stat.S_ISREG(details.st_mode) or details.st_uid != os.getuid() or details.st_nlink != 1
                or stat.S_IMODE(details.st_mode) != 0o600 or not 1 <= details.st_size <= MAX_BYTES):
            raise RuntimeError(INVALID)
        content = source.read(MAX_BYTES + 1)
        if len(content) != details.st_size:
            raise RuntimeError(INVALID)
        return content.decode("ascii")


def read_settings(value):
    """只识别本项目生成的五行。每项必须唯一，禁止插值、注释、引号和任意额外命令。"""
    try:
        path = Path(value)
        if not value or value != str(path) or path.resolve(strict=True) != path:
            raise RuntimeError(INVALID)
        text = read_private_file(path)
        config = {}
        for line in text.removesuffix("\n").split("\n"):
            name, sep, item = line.removeprefix("export ").partition("=")
            if (not line.startswith("export ") or not sep or name in config or name not in FORMAT
                    or not re.fullmatch(FORMAT[name], item)):
                raise RuntimeError(INVALID)
            config[name] = item
        if config.keys() != FORMAT.keys():
            raise RuntimeError(INVALID)
        return config
    except (ValueError, RuntimeError, OSError):
        # 原始异常可能带文件名或行内容。只保留固定提示，禁止把运维配置写入启动日志。
        raise RuntimeError(INVALID) from None


def check_store(config, public_port, db_port):
    """探针仅访问显式配置的回环端口，不发凭据、不使用代理、不跟随跳转。私有桶仍由应用逐次检查。"""
    port = int(config["MIYU_MINIO_ENDPOINT"].rsplit(":", 1)[1])
    if not 1024 <= port <= 65535 or port in (public_port, db_port):
        raise RuntimeError("MinIO 需使用与工作台和数据库不同的本机端口，范围为 1024 至 65535。")
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
    try:
        connection.request("GET", "/minio/health/ready")
        response = connection.getresponse()
        if (response.status == 200 and response.getheader("Server") == "MinIO"
                and response.getheader("X-Amz-Request-Id")):
            return
    except (OSError, http.client.HTTPException):
        pass
    finally:
        connection.close()
    raise RuntimeError("MinIO 未就绪。请先用原演示目录运行 serve，再启动工作台。")


def configure(mode, env):
    """核对启动模式、端口及唯一的配置来源。未显式启用时不探测对象服务。"""
    if mode not in ("https", "gateway"):
        raise RuntimeError("请通过 start.sh 选择工作台启动方式。")
    public = env.get("MIYU_HTTPS_PORT", "8443")
    if not re.fullmatch(r"[1-9][0-9]{0,4}", public) or not (1024 if mode == "gateway" else 1) <= int(public) <= 65535:
        raise RuntimeError("工作台端口不正确。网关请使用 1024 至 65535 之间的整数。")
    if any(key in env for key in FORMAT) or any(key.startswith("MIYU_STORAGE_MINIO") for key in env):
        raise RuntimeError("检测到重复或直接导出的存储配置。请清除后仅指定 MIYU_MINIO_ENV_FILE。")
    if APP_FILE not in env:
        if STORE_ID in env:
            raise RuntimeError("一体启动缺少本次存储配置，未改用本地目录。")
        return {"MIYU_STORAGE_PROVIDER": "local"}
    config = read_settings(env[APP_FILE])
    # 协调器启动的端口与桶名必须在构建前后相同。路径上的配置即使被替换成另一份合法配置，
    # 也不能转去连接另一服务。标记不携带访问账号或凭据，单独运行网关时无需传入。
    if STORE_ID in env and env[STORE_ID] != config["MIYU_MINIO_ENDPOINT"] + "/" + config["MIYU_MINIO_BUCKET"]:
        raise RuntimeError("演示存储端口或桶名与本次启动不符，请核对原目录。")
    check_store(config, int(public), int(env.get("MIYU_DB_PORT", "13306")))
    return config


def main():
    if len(sys.argv) != 3 or sys.argv[1] not in ("check", "run"):
        raise RuntimeError("请通过 start.sh 启动工作台。")
    action, mode = sys.argv[1:]
    config = configure(mode, os.environ)
    if action == "check":
        return

    # 构建期间保留原库和密文路径，登录、文件和数据库密钥仅在构建后才由 start.sh 交给这里。
    jar = ROOT / "backend/target/miyu-backend-0.0.1-SNAPSHOT.jar"
    if os.environ.get("SPRING_PROFILES_ACTIVE") != "mysql,https" or not jar.is_file() or jar.is_symlink():
        raise RuntimeError("请检查本次工作台构建结果并使用 start.sh 启动。")
    env = dict(os.environ)
    env.pop(APP_FILE, None)
    env.pop(STORE_ID, None)
    env.update(config)
    if config["MIYU_STORAGE_PROVIDER"] == "minio":
        print("新原件加密后写入指定的本机 MinIO。", flush=True)
    if mode == "gateway":
        args = [sys.executable, "-IB", str(HERE / "nginx/gateway.py"), str(jar)]
    else:
        print("正在启动密屿直连工作台，启动后打开以下地址。", flush=True)
        print(f"https://localhost:{env.get('MIYU_HTTPS_PORT', '8443')}/", flush=True)
        args = ["/bin/bash", str(HERE / "run-jar.sh"), str(jar)]
    os.execve(args[0], args, env)


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as failure:
        sys.exit(str(failure))
    except (ValueError, OSError):
        sys.exit("工作台启动失败，请核对工具、端口和运行目录。")
