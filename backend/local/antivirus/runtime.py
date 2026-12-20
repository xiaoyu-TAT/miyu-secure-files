#!/usr/bin/env python3
"""密屿本机 ClamAV。start 幂等启动，status 核验配置与就绪，update 更新签名并重启，
stop 仅停止密屿专属容器，verify 在内存中复验并向标准输出写脱敏 JSON。
脚本只读取本目录的网关与配置，不挂载业务文件或接收用户路径。
"""
from datetime import datetime, timezone
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import socket
import struct
import subprocess
import sys
import time
import zipfile

HERE = Path(__file__).resolve().parent
# 官方 1.5.5-debian 多架构清单，更新程序和更新签名是两项独立操作。
IMAGE = "clamav/clamav@sha256:e079692100c1c8b4d615dcecf9f198f192193cd384c66575680859823868676a"
NAME = "miyu-antivirus-local-v1"
VOLUME = "miyu-antivirus-signatures-v1"
LABEL = "cn.miyu.antivirus"
ENDPOINT = ("127.0.0.1", 3310)
MOUNT = f"type=volume,source={VOLUME},target=/var/lib/clamav"
ISOLATION = ("--user", "clamav", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
             "--memory", "3g", "--pids-limit", "48", "--no-healthcheck")
BRIDGE = "com.docker.network.bridge.enable_icc"
FILES = ("gateway.pl", "clamd.conf")


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def docker(*args, timeout=30):
    """始终用参数数组调用本机 Docker。故障信息不转录私有路径或 Docker 诊断。"""
    result = subprocess.run(["docker", *args], stdin=subprocess.DEVNULL, capture_output=True,
                            text=True, timeout=timeout)
    require(result.returncode == 0, "Docker 操作失败，请核对本地引擎、镜像和专用资源。")
    return result.stdout.strip()


def local_only():
    """远程 Docker 无法兑现本机回环地址和挂载约束。"""
    endpoint = None if os.environ.get("DOCKER_CONTEXT") else os.environ.get("DOCKER_HOST")
    endpoint = endpoint or docker("context", "inspect", "--format", '{{(index .Endpoints "docker").Host}}')
    require(endpoint.startswith(("unix://", "npipe://")), "检测引擎只支持本机 Docker。")


def inspect_owned(kind, name, group):
    """同名资源须由该工具创建。拒绝接管用户已有的同名数据库卷、网络或容器。"""
    if name not in docker(kind, "ls", *(["-a"] if kind == "container" else []),
                          "--format", "{{.Names}}" if kind == "container" else "{{.Name}}").splitlines():
        return None
    obj = json.loads(docker(kind, "inspect", name))[0]
    labels = obj["Config"]["Labels"] if kind == "container" else obj["Labels"]
    require((labels or {}).get(LABEL) == group + "-v1", "检测到同名非项目资源，已停止操作。")
    return obj


def current():
    return inspect_owned("container", NAME, "runtime")


def check_config(obj):
    """启动与复验均验证实际 Docker 状态，防止把其他服务的 PONG 误记为通过。"""
    require(obj and obj["State"]["Running"], "本机检测引擎未运行。")
    host = obj["HostConfig"]
    require(obj["Config"]["Image"] == IMAGE and obj["Config"]["User"] == "clamav"
            and obj["Config"]["Entrypoint"] == ["/usr/bin/perl"] and obj["Config"]["Cmd"] == ["/opt/gateway.pl"]
            and host["ReadonlyRootfs"] and not host["Privileged"] and host["CapDrop"] == ["ALL"]
            and "no-new-privileges" in host["SecurityOpt"] and "noexec" in host["Tmpfs"]["/tmp"],
            "检测容器身份或隔离配置不符。")
    expected = {"3310/tcp": [{"HostIp": ENDPOINT[0], "HostPort": str(ENDPOINT[1])}]}
    bridge = inspect_owned("network", NAME, "network")
    require(obj["NetworkSettings"]["Ports"] == expected and host["PortBindings"] == expected
            and host["NetworkMode"] == NAME and bridge and bridge["Options"].get(BRIDGE) == "false",
            "端口或专用网络配置不符。")
    mounts = obj["Mounts"]
    expected_paths = {"/opt/" + file for file in FILES} | {"/var/lib/clamav"}
    require(len(mounts) == 3 and {m["Destination"] for m in mounts} == expected_paths
            and all(not m["RW"] for m in mounts)
            and any(m.get("Name") == VOLUME and m["Destination"] == "/var/lib/clamav" for m in mounts)
            and inspect_owned("volume", VOLUME, "signatures"), "只读挂载范围不符。")
    live = docker("exec", NAME, "sha256sum", *("/opt/" + f for f in FILES)).splitlines()
    require([line.split()[0] for line in live] == [digest(f) for f in FILES],
            "网关文件和本机版本不一致。请停止后重新启动。")


def digest(filename):
    return hashlib.sha256((HERE / filename).read_bytes()).hexdigest()


def exchange(command, data=None):
    """一条连接仅发送一个固定命令。分片长度按网络字节序编码，响应必须有 NUL。"""
    with socket.create_connection(ENDPOINT, timeout=2) as conn:
        conn.settimeout(15)
        conn.sendall(command + b"\0")
        if data is not None:
            for i in range(0, len(data), 65536):
                block = data[i:i + 65536]
                conn.sendall(struct.pack(">I", len(block)) + block)
            conn.sendall(b"\0" * 4)
        out = bytearray()
        while len(out) < 1024:
            part = conn.recv(1024)
            if not part:
                break
            out.extend(part)
            if out.endswith(b"\0"):
                return bytes(out[:-1])
    raise RuntimeError("未收到完整的检测响应。")


def version():
    require(exchange(b"zPING") == b"PONG", "检测引擎未就绪。")
    result = exchange(b"zVERSION").decode("ascii")
    require(re.fullmatch(r"ClamAV 1\.5\.5/[0-9]+/[a-zA-Z0-9: ]{15,40}", result), "引擎版本不符。")
    return result


def prepare():
    if IMAGE not in docker("image", "ls", "--digests", "--format", "{{.Repository}}@{{.Digest}}").splitlines():
        docker("pull", IMAGE, timeout=600)
    if not inspect_owned("network", NAME, "network"):
        docker("network", "create", "--opt", BRIDGE + "=false", "--label", LABEL + "=network-v1", NAME)
    network = inspect_owned("network", NAME, "network")
    require(network and network["Options"].get(BRIDGE) == "false", "专用网络未开启隔离。")
    new = not inspect_owned("volume", VOLUME, "signatures")
    if new:
        docker("volume", "create", "--label", LABEL + "=signatures-v1", VOLUME)
    require(inspect_owned("volume", VOLUME, "signatures"), "签名卷未就绪。")
    return new


def refresh_due():
    """读取 FreshClam 日库头中的构建时间。镜像日期、卷内文件修改时间都不能代替签名时间。"""
    stamp = docker("run", "--rm", *ISOLATION, "--network", "none", "--mount", MOUNT + ",readonly",
                   "--entrypoint", "sh", IMAGE, "-ec",
                   'for path in /var/lib/clamav/daily.cld /var/lib/clamav/daily.cvd; do '
                   'if test -f "$path"; then head -c 512 "$path" | cut -d: -f9; break; fi; done')
    return not re.fullmatch("[0-9]{10}", stamp) or not -3600 <= time.time() - int(stamp) < 2 * 86400


def refresh():
    """单独的更新器可联网且只挂签名卷。必须在扫描服务停止后使用。"""
    config = ("DatabaseMirror database.clamav.net\nScriptedUpdates yes\nConnectTimeout 10\n"
              "ReceiveTimeout 45\nMaxAttempts 1\n")
    try:
        docker("run", "--rm", "--name", NAME + "-update", *ISOLATION,
               "--mount", MOUNT, "--entrypoint", "sh", IMAGE, "-ec",
               'printf "%s" "$1" >/tmp/freshclam.conf; exec freshclam --config-file=/tmp/freshclam.conf --stdout',
               "freshclam", config, timeout=300)
    except (RuntimeError, subprocess.TimeoutExpired) as exc:
        raise RuntimeError("签名更新失败，检测服务未启动。请检查网络并稍后运行 update。") from exc


def stop():
    obj = current()
    if obj:
        if obj["State"]["Running"]:
            docker("stop", "-t", "5", obj["Id"])
        docker("rm", obj["Id"])


def start(update=False):
    """不足两天可离线复用。日库满 48 小时即使引擎仍在运行也先停机更新。"""
    obj = current()
    if obj and obj["State"]["Running"] and not update:
        check_config(obj)
        if not refresh_due():
            return version()
        update = True
    if obj:
        stop()
    new = prepare()
    # 新卷先使用官方镜像初始化，然后执行一次更新。已更新的卷可直接复用。
    if update or new or refresh_due():
        refresh()
    mounts = []
    for name in FILES:
        file = HERE / name
        require(file.is_file() and not file.is_symlink(), "缺少受检配置文件。")
        mounts += ["--mount", f"type=bind,source={file},target=/opt/{name},readonly"]
    # 先创建再启动，只回收本次申请到的精确 ID，避免端口冲突时误删其他实例。
    container_id = docker("create", "--init", "--name", NAME, "--label", LABEL + "=runtime-v1", *ISOLATION,
               "--read-only", "--tmpfs", "/tmp:rw,noexec,nosuid,nodev,size=768m,mode=1777",
               "--network", NAME, "--publish", f"{ENDPOINT[0]}:{ENDPOINT[1]}:3310", "--mount", MOUNT + ",readonly",
               *mounts, "--entrypoint", "/usr/bin/perl", IMAGE, "/opt/gateway.pl")
    try:
        docker("start", container_id)
        deadline = time.monotonic() + 100
        while time.monotonic() < deadline:
            require((current() or {}).get("State", {}).get("Running"), "引擎退出，请使用 update 更新签名。")
            try:
                answer = version()
            except (OSError, RuntimeError):
                time.sleep(0.5)
                continue
            check_config(current())
            return answer
        raise RuntimeError("检测引擎就绪超时。")
    except BaseException:
        if (current() or {}).get("Id") == container_id:
            docker("rm", "-f", container_id)
        raise


def databases():
    """用同一容器中的官方 sigtool 校验三个库。输出仅保留版本与数量。"""
    result = {}
    for name in ("main", "bytecode", "daily"):
        value = docker("exec", NAME, "sh", "-ec",
                       'f=/var/lib/clamav/"$1"; if test -f "$f.cld"; then sigtool -i "$f.cld"; '
                       'else sigtool -i "$f.cvd"; fi', "sigtool", name)
        require("Verification OK." in value, "签名库校验未通过。")
        fields = dict(row.split(": ", 1) for row in value.splitlines() if ": " in row)
        result[name] = dict(version=int(fields["Version"]), signatures=int(fields["Signatures"]),
                            built=fields["Build time"], sigtoolVerified=True)
    return result


def verify():
    """仅使用在内存构造的普通文本和 EICAR 官方无害标记，不读业务原件。"""
    obj = current()
    check_config(obj)
    release = version()
    db = databases()
    require(int(release.split("/")[1]) == db["daily"]["version"], "引擎未加载最新本机签名。")
    marker = br'X5O!P%@AP[4\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*'
    require(len(marker) == 68, "EICAR 样本长度异常。")
    checks = []
    for label, body, detect in (("text", b"Sample office document\n", False),
                                ("upload_limit", b"k" * 20_000_000, False),
                                ("eicar", marker, True)):
        response = exchange(b"zINSTREAM", body)
        require(response == b"stream: OK" if not detect else response.endswith(b" FOUND")
                and b"eicar" in response.lower(), "合成样本判定不符。")
        checks.append(dict(sample=label, bytes=len(body), result="FOUND" if detect else "OK"))
    files = io.BytesIO()
    with zipfile.ZipFile(files, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("marker.txt", marker)
    response = exchange(b"zINSTREAM", files.getvalue())
    require(response.endswith(b" FOUND") and b"eicar" in response.lower(), "压缩包内标记未检出。")
    checks.append(dict(sample="eicar_zip", bytes=len(files.getvalue()), result="FOUND"))
    require(version() == release, "检测期间引擎发生切换。")
    return dict(completedAt=datetime.now(timezone.utc).isoformat(timespec="seconds"),
                image=IMAGE, engine=release, databases=db, endpoint=f"{ENDPOINT[0]}:{ENDPOINT[1]}",
                protocol="zINSTREAM", checks=checks, syntheticOnly=True,
                isolation=dict(readonlyRoot=True, allCapabilitiesDropped=True, privateSocket=True,
                               databaseReadOnly=True, businessFilesMounted=False, localBridgeIcc=False),
                sourceSha256={f: digest(f) for f in (*FILES, "runtime.py")})


def execute(action):
    """本机多次启动按顺序执行，避免两个启动请求同时写签名卷。"""
    if action == "verify":
        print(json.dumps(verify(), indent=2, ensure_ascii=False))
    elif action == "stop":
        stop()
        print("密屿检测引擎已停止，签名卷保留。")
    elif action == "status":
        check_config(current())
        print(version())
    else:
        print(start(action == "update"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["start", "status", "update", "stop", "verify"])
    action = parser.parse_args().action
    try:
        local_only()
        if os.name == "posix":
            import fcntl
            with Path(__file__).open("rb") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                execute(action)
        else:
            execute(action)
    except RuntimeError as exc:
        sys.exit(str(exc))
    except (OSError, subprocess.TimeoutExpired, ValueError, KeyError, TypeError):
        sys.exit("本机引擎检查失败，请核对 Docker、端口及签名状态。")
