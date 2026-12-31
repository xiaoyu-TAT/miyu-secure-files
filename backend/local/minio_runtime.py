#!/usr/bin/env python3
"""为本机合成演示显式创建或前台运行私有 MinIO。初始化只接受项目外的新目录。"""

import argparse
import contextlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import stat
import subprocess
import sys
import time


def executable(variable, name):
    """显式指定时只认该绝对路径，否则先查 PATH，再查本机指南约定的独立工具目录。"""
    target = os.environ.get(variable)
    if target is None:
        target = shutil.which(name) or Path.home() / "miyu-minio-tools" / name
    if not Path(target).is_absolute() or not Path(target).is_file() or not os.access(target, os.X_OK):
        raise RuntimeError(f"请准备可执行的 {name} 或通过 {variable} 指定其绝对路径")
    return str(Path(target).resolve(strict=True))


def private_file(path, content):
    """独占创建运行配置，严禁覆盖已有凭据，也不将值放入命令行或控制台。"""
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as output:
        output.write(content)


def initialize(directory, port):
    """创建全新单机实例。启动失败保留现场，不允许用新口令接管任何现存目录。"""
    if directory.exists() or directory.is_symlink() or not 1024 <= port <= 65535:
        raise RuntimeError("初始化需要新目录和有效的回环端口")
    directory.mkdir(mode=0o700)
    (directory / "objects").mkdir(mode=0o700)
    (directory / "tmp").mkdir(mode=0o700)
    settings = dict(kind="miyu-minio-demo-v1", port=port, bucket="miyu-" + secrets.token_hex(8),
                    user=secrets.token_hex(10), password=secrets.token_hex(32))
    private_file(directory / "server.json", json.dumps(settings))
    return settings


def isolated_env(directory):
    """守护进程和管理工具都不继承终端的代理、别名、签名凭据或外部身份提供方。"""
    return dict(HOME=str(directory), TMPDIR=str(directory / "tmp"), GOMAXPROCS="2")


@contextlib.contextmanager
def server(directory, settings, *, cancelled=None):
    """只监听本机。控制台、自动更新和原始日志输出关闭，子进程随调用者退出。"""
    port = settings["port"]
    # 不把另一实例的就绪响应当成本次启动成功，也不在占用中的端口执行初始化。
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        probe.bind(("127.0.0.1", port))
    env = dict(isolated_env(directory), MINIO_ROOT_USER=settings["user"], MINIO_ROOT_PASSWORD=settings["password"],
               MINIO_BROWSER="off", MINIO_UPDATE="off")
    with subprocess.Popen([executable("MIYU_MINIO_BINARY", "minio"), "server", "--address", f"127.0.0.1:{port}",
                           directory / "objects"], env=env, cwd=directory, stdin=subprocess.DEVNULL,
                          # 一体入口负责协调退出。子进程不抢先接收终端中断，以免关闭顺序颠倒。
                          start_new_session=cancelled is not None,
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as process:
        try:
            deadline = time.monotonic() + 30
            while True:
                if cancelled is not None and cancelled():
                    raise InterruptedError
                if process.poll() is not None or time.monotonic() >= deadline:
                    raise RuntimeError("临时 MinIO 未就绪，请核对端口和工具版本")
                connection = http.client.HTTPConnection("127.0.0.1", port, timeout=1)
                try:
                    connection.request("GET", "/minio/health/ready")
                    if connection.getresponse().status == 200 and process.poll() is None:
                        break
                except (OSError, http.client.HTTPException):
                    pass  # 进程尚未完成初始化，等待下一次探测。
                finally:
                    connection.close()
                time.sleep(0.15)
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


def provision(directory, settings):
    """预建专用私桶，在内存接收由服务端签发的受限账号。应用永远不需要管理凭据。"""
    bucket = settings["bucket"]
    resource = "arn:aws:s3:::" + bucket
    # 已批准的销毁需要逐个核对精确对象的所有版本，不能只写一个删除标记。
    # 新权限仍限于本次新建的随机私桶，不赋予修改桶策略、启停版本管理或访问其他桶的能力。
    policy = dict(Version="2012-10-17", Statement=[
        dict(Effect="Allow", Action=["s3:GetBucketLocation", "s3:GetBucketPolicy", "s3:ListBucket",
                                   "s3:ListBucketVersions"], Resource=[resource]),
        dict(Effect="Allow", Action=["s3:GetObject", "s3:PutObject", "s3:DeleteObject",
                                   "s3:DeleteObjectVersion"], Resource=[resource + "/*"])])
    private_file(directory / "policy.json", json.dumps(policy))
    env = dict(isolated_env(directory), MC_UPDATE="off", MC_DISABLE_PAGER="1",
               MC_HOST_miyu=f"http://{settings['user']}:{settings['password']}@127.0.0.1:{settings['port']}")
    mc = executable("MIYU_MC_BINARY", "mc")

    def manage(*arguments):
        return subprocess.run([mc, "--json", *arguments], env=env, cwd=directory, capture_output=True,
                              check=True, timeout=30).stdout

    # 不使用 --ignore-existing，也不为已有桶修改策略。默认无匿名访问，应用每次读写前另行确认。
    manage("mb", "miyu/" + bucket)
    account = json.loads(manage("admin", "accesskey", "create", "miyu/", "--policy", "policy.json"))
    if (account.get("status") != "success"
            or not re.fullmatch(r"[A-Za-z0-9_+=/-]+", account.get("accessKey", ""))
            or not re.fullmatch(r"[A-Za-z0-9_+=/-]+", account.get("secretKey", ""))):
        raise RuntimeError("未取得受限的临时存储账号")
    return dict(MIYU_STORAGE_PROVIDER="minio", MIYU_MINIO_ENDPOINT=f"http://127.0.0.1:{settings['port']}",
                MIYU_MINIO_BUCKET=bucket, MIYU_MINIO_ACCESS_KEY=account["accessKey"], MIYU_MINIO_SECRET_KEY=account["secretKey"])


def existing(directory):
    """普通 serve 与一体入口共用重启检查。校验在启动服务前完成，缺桶、缺元数据时不能由服务重建。"""
    if (not directory.is_absolute() or directory.resolve() != directory
            or directory.is_relative_to(Path(__file__).resolve().parents[2])):
        raise RuntimeError("演示目录须位于项目外，不能是链接")

    def require_item(path, folder=False):
        try:
            info = path.lstat()
        except FileNotFoundError:
            raise RuntimeError("未找到完整的演示存储。首次使用请先显式初始化，已有资料请恢复原目录。") from None
        valid = stat.S_ISDIR(info.st_mode) if folder else (
            stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size > 0)
        if not valid or info.st_uid != os.getuid() or info.st_mode & 0o077:
            raise RuntimeError("请核对演示目录的归属、文件类型与私有权限")
        return info

    objects = directory / "objects"
    for path in [directory, objects, directory / "tmp"]:
        require_item(path, True)
    configuration = directory / "server.json"
    require_item(directory / "app.env")
    if require_item(configuration).st_size > 2048:
        raise RuntimeError("演示存储配置无效")
    settings = json.loads(configuration.read_text(encoding="ascii"))
    if (not isinstance(settings, dict) or settings.get("kind") != "miyu-minio-demo-v1"
            or not re.fullmatch(r"miyu-[0-9a-f]{16}", settings["bucket"])
            or not re.fullmatch(r"[0-9a-f]{20}", settings["user"])
            or not re.fullmatch(r"[0-9a-f]{64}", settings["password"])
            or not isinstance(settings["port"], int) or not 1024 <= settings["port"] <= 65535):
        raise RuntimeError("演示存储配置无效")
    system = objects / ".minio.sys"
    catalog = system / "buckets" / settings["bucket"]
    for folder in [objects / settings["bucket"], system, system / "buckets", catalog]:
        require_item(folder, True)
    require_item(system / "format.json")
    # 指南中的单盘版本将桶元数据存为含有 xl.meta 的目录，有些旧实例为单个普通文件。
    metadata = catalog / ".metadata.bin"
    if metadata.is_dir():
        require_item(metadata, True)
        require_item(metadata / "xl.meta")
    else:
        require_item(metadata)
    return settings


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("init", "serve"))
    parser.add_argument("directory", type=Path, help="独立的演示目录，父目录应已存在")
    parser.add_argument("--port", type=int, help="只在首次初始化时指定回环端口，默认 19000")
    args = parser.parse_args()
    path = args.directory.expanduser()
    if path.is_symlink() or path.resolve().is_relative_to(Path(__file__).resolve().parents[2]):
        raise RuntimeError("演示目录须位于项目外，不能是链接")
    directory = path.resolve()
    if args.command == "init":
        executable("MIYU_MINIO_BINARY", "minio")
        executable("MIYU_MC_BINARY", "mc")
        settings = initialize(directory, 19000 if args.port is None else args.port)
        with server(directory, settings):
            config = provision(directory, settings)
            private_file(directory / "app.env", "".join(f"export {k}={v}\n" for k, v in config.items()))
        print("私有演示桶已初始化并停机。默认目录可用 ./start.sh enterprise 启动。采用自定义目录时请设置 MIYU_MINIO_HOME。")
        return

    if args.port is not None:
        raise RuntimeError("重启时沿用初始化端口，请省略 --port")
    settings = existing(directory)
    with server(directory, settings) as process:
        print("本机私有对象存储已就绪。按 Ctrl+C 停止，保留已有密文。", flush=True)
        if process.wait() != 0:
            raise RuntimeError("本机私有对象存储已停止")


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except KeyboardInterrupt:
        pass
    except RuntimeError as error:
        sys.exit(str(error))
    except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError):
        sys.exit("本机对象存储启动或初始化失败，请核对目录、端口和工具版本。")
