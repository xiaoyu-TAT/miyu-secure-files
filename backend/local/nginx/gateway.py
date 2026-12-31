#!/usr/bin/env python3
"""密屿本机 HTTPS 入口。由 start.sh 在同一套实例完成准备后传入本次 JAR。

阅读顺序为 serve、prepare、ready。Nginx 在用户端口提供首页和资源，其他请求经双向 TLS
到随机回环端口。临时客户端证书只用于本轮内部连接，不修改系统信任、项目 CA 或原有业务密钥。
"""
from contextlib import contextmanager
import http.client
import json
import os
from pathlib import Path
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import time

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parents[2]


def check(condition, message):
    """失败只报告明确阶段和可操作提示，避免输出异常中的路径、凭证或请求。"""
    if not condition:
        raise RuntimeError(message)


def free_port(exclude):
    """由系统分配独立回环端口。选址后仍有绑定竞争，启动时须同时校验证书、进程和健康状态。"""
    for _ in range(8):
        with socket.socket() as candidate:
            candidate.bind(("127.0.0.1", 0))
            port = candidate.getsockname()[1]
            if port != exclude:
                return port
    raise RuntimeError("无法选择独立的后端回环端口。")


def prepare(folder, certs, dist, public, internal, tools):
    """仅把已有证书和构建目录用固定文件名引用。配置模板只接受数字，目录含空格也不参与指令拼接。"""
    for name in ("ca.pem", "server.pem", "server.key"):
        original = certs / name
        check(original.is_file() and not original.is_symlink(), "本机 HTTPS 证书资料不完整。")
        (folder / name).symlink_to(original)
    check((dist / "index.html").is_file() and (dist / "assets").is_dir()
          and not any(entry.is_symlink() for entry in dist.rglob("*")), "请核对本次工作台构建目录。")
    (folder / "ui").symlink_to(dist, target_is_directory=True)

    # 私有目录内生成只用于 TLS 客户端的临时证书，Java 只信任这一张。独立于浏览器所信任的服务端 CA。
    # 使用精确证书信任，不保留可继续签发其他客户端证书的 CA 私钥。
    client = subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-sha256",
                             "-days", "2", "-subj", "/CN=Miyu Local Gateway",
                             "-addext", "basicConstraints=critical,CA:FALSE",
                             "-addext", "keyUsage=critical,digitalSignature", "-addext", "extendedKeyUsage=clientAuth",
                             "-keyout", "client.key", "-out", "client.pem"],
                            cwd=folder, env=tools, stdin=subprocess.DEVNULL, capture_output=True, timeout=30)
    check(client.returncode == 0, "网关内部证书准备失败，请核对 OpenSSL。")
    template = (HERE / "nginx.conf.template").read_text(encoding="utf-8")
    config = template.replace("@@PUBLIC@@", str(public)).replace("@@BACKEND@@", str(internal))
    (folder / "nginx.conf").write_text(config, encoding="utf-8")
    # 解析配置前就指定独立错误输出，避免命令启动阶段接触全局日志、PID 和临时目录。
    command = ["nginx", "-e", "/dev/null", "-p", str(folder) + "/", "-c", "nginx.conf"]
    checked = subprocess.run([*command, "-t"], cwd=folder, env=tools, stdin=subprocess.DEVNULL,
                             capture_output=True, timeout=15)
    check(checked.returncode == 0, "本机网关配置检查未通过，请核对 Nginx 的 HTTPS 支持与证书。")
    return command


def tls(folder, client=False):
    """只信任本项目本次使用的 CA，保持主机名校验。客户端证书只给内部健康探针使用。"""
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations(cafile=str(folder / "ca.pem"))
    if client:
        context.load_cert_chain(folder / "client.pem", folder / "client.key")
    return context


def health(port, context, proxy=False):
    """匿名探针不发送业务凭据，不跟随重定向。网关启动后还需核实是 Nginx 回源的响应。"""
    connection = http.client.HTTPSConnection("127.0.0.1", port, context=context, timeout=3)
    try:
        connection.request("GET", "/actuator/health")
        response = connection.getresponse()
        return (response.status == 200 and (not proxy or response.getheader("X-Miyu-Gateway") == "nginx")
                and json.loads(response.read(256)) == {"status": "UP"})
    finally:
        connection.close()


def ready(port, context, processes, proxy=False):
    """只等待本轮仍存活的子进程。证书错误不降级、不跳过，不把相同端口的其他程序当作本实例。"""
    deadline = time.monotonic() + (15 if proxy else 90)
    while time.monotonic() < deadline and all(child.poll() is None for child in processes):
        try:
            if health(port, context, proxy):
                return
        except ssl.SSLCertVerificationError:
            raise RuntimeError("本机证书或回环主机校验失败。") from None
        except (OSError, http.client.HTTPException):
            pass
        time.sleep(0.25)
    raise RuntimeError("网关未能正常转发，请核对用户端口与双向证书。" if proxy else "后端未就绪，请核对本机服务和数据库。")


def reject_direct(port, context):
    """发布前用没有内部证书的正常客户端复核拒绝。任何 HTTP 响应均说明内部 TLS 边界未成立。"""
    try:
        health(port, context)
    except ssl.SSLCertVerificationError:
        raise RuntimeError("后端服务端证书不匹配。") from None
    except (ssl.SSLError, ConnectionResetError, BrokenPipeError, http.client.RemoteDisconnected):
        return
    raise RuntimeError("后端允许无网关证书的连接，已停止发布入口。")


def stop(child):
    """只回收当前启动器持有的前台进程。先停入口，再停止写入，最后才清理临时客户端证书。"""
    if child is not None and child.poll() is None:
        child.terminate()
        try:
            child.wait(timeout=20)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait(timeout=10)


@contextmanager
def serve(jar, env, cwd=PROJECT):
    """双向 TLS 成功、裸直连被拒、外层探针通过后才交给使用方。任一阶段失败都会停止已启动的进程。"""
    public = int(env.get("MIYU_HTTPS_PORT", "8443"))
    check(1024 <= public <= 65535, "请指定 1024 到 65535 范围内的本机 HTTPS 端口。")
    check(jar.is_file() and {"mysql", "https"}.issubset(env.get("SPRING_PROFILES_ACTIVE", "").split(",")),
          "请通过项目启动脚本准备数据库与 HTTPS 工作台。")
    internal = free_port(public)
    state = cwd / env.get("MIYU_LOCAL_STATE_DIRECTORY", "backend/.local")
    certs = cwd / env.get("MIYU_HTTPS_DIRECTORY", "backend/.local/https")
    dist = cwd / env.get("MIYU_FRONTEND_DIRECTORY", "frontend/dist")
    check(state.is_dir() and not state.is_symlink(), "请核对本轮独立运行目录。")
    # Nginx 和签发内部证书的子进程均不继承应用的会话、数据库、私有存储等配置。
    tools = {"PATH": env["PATH"]}
    with tempfile.TemporaryDirectory(prefix="gateway-", dir=state) as directory:
        folder = Path(directory).absolute()
        command = prepare(folder, certs.absolute(), dist.absolute(), public, internal, tools)
        browser, private = tls(folder), tls(folder, client=True)
        # server.ssl 属性使用 Spring Boot 的环境变量形式。保留同一数据源、存储、账号和证书配置，
        # 仅将监听端口换到回环内侧，关闭对客户端转发头的解释，强制校验内部客户端证书。
        app = dict(env, SERVER_ADDRESS="127.0.0.1", SERVER_PORT=str(internal), MIYU_HTTPS_PORT=str(internal),
                   SERVER_FORWARDHEADERSSTRATEGY="none", SERVER_SSL_CLIENTAUTH="need",
                   SERVER_SSL_TRUSTCERTIFICATE=(folder / "client.pem").as_uri())
        java = nginx = None
        try:
            java = subprocess.Popen(["/bin/bash", HERE.parent / "run-jar.sh", jar], cwd=cwd, env=app,
                                    start_new_session=True, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                    stderr=subprocess.DEVNULL)
            ready(internal, private, [java])
            reject_direct(internal, browser)
            nginx = subprocess.Popen(command, cwd=folder, env=tools, start_new_session=True,
                                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            ready(public, browser, [java, nginx], proxy=True)
            yield public, internal, folder, java, nginx
        finally:
            stop(nginx)
            stop(java)


def main():
    """启动器只展示浏览器入口。退出、终端关闭和外部正常停止都经由上下文管理器回收本轮进程。"""
    os.umask(0o077)
    check(len(sys.argv) == 2, "请通过项目的网关启动命令运行。")

    def close(*_):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, close)
    signal.signal(signal.SIGHUP, close)
    with serve(Path(sys.argv[1]).absolute(), os.environ) as (public, _, _, java, nginx):
        print(f"密屿工作台已就绪\nhttps://localhost:{public}/", flush=True)
        while java.poll() is None and nginx.poll() is None:
            time.sleep(0.5)
        raise RuntimeError("本机工作台进程意外退出，已停止对应入口。")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("本次网关与后端已停止。")
    except RuntimeError as error:
        sys.exit(str(error))
    except (OSError, ValueError, subprocess.SubprocessError, http.client.HTTPException):
        sys.exit("网关启动失败，请核对本机端口、工具、证书和项目运行目录。")
