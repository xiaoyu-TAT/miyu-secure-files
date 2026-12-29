"""核对本地变更和仓库外的逐文件清单。只查路径，不读取变更文件正文或判断发布授权。

从仓库内运行 python3 -B backend/local/check_scope.py --allow-file /外部清单 [--base SHA]。
仅提供 --base 时用于 CI 的敏感路径检查，allowlistChecked 固定为 0。
"""
import argparse
import json
from pathlib import Path
import re
import subprocess


# 与仓库忽略规则分开维护，避免强制暂存或修改忽略规则后带入私有状态与原始证据。
PRIVATE = {
    ".git", ".local", ".aws", ".ssh", ".codex", ".agents", ".idea", ".vscode",
    "node_modules", "target", "dist", "coverage", "__pycache__", "output", "outputs",
    "test-results", "playwright-report", "screenshots", "artifacts", "logs", "raw",
    ".npmrc", ".netrc", ".pypirc", "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa",
}
SECRET = re.compile(
    r"(^|[._-])(env|secrets?|credentials?|passwords?|tokens?|api[-_]?keys?|private[-_]?keys?|"
    r"deepseek[-_]?keys?|raw|traces?|screenshots?|stdout|stderr)([._-]|$)"
)
SUFFIXES = (
    ".key", ".pem", ".p12", ".pfx", ".jks", ".keystore", ".srl", ".crt", ".der", ".cer",
    ".log", ".dump", ".sqlite", ".sqlite3", ".db", ".har", ".pcap", ".zip", ".tar", ".gz",
    ".class", ".pyc", ".jar", ".war", ".webm", ".mp4", ".jsonl", ".ndjson", ".out",
)


def blocked(name, root):
    """精确匹配原路径，拒绝路径别名、通配符、符号链接及私有目录。删除的旧文件可不存在。"""
    parts = name.split("/")
    if (not name.isprintable() or any(c in name for c in "\\:*?[]")
            or any(p in {"", ".", ".."} or p.strip() != p for p in parts)):
        return True
    lower = name.casefold()
    if (any(p in PRIVATE or SECRET.search(p) for p in lower.split("/"))
            or re.search(r"(^|/)(keys?|deepseek|id_rsa|id_ed25519)(\.|$)", lower)
            or re.search(r"\.(key|pem|p12|pfx|log|har)\.", lower)
            or lower.endswith(SUFFIXES)
            or (lower.startswith("docs/security-evidence/")
                and (len(parts) != 3 or not lower.endswith(".json")))):
        return True
    path = root
    for part in parts:
        path = path / part
        if path.is_symlink():
            return True
    return path.exists() and not path.is_file()


def git(root, *args):
    """不刷新索引，不转发 Git 的输出或异常详情，避免暴露路径和环境信息。"""
    return subprocess.run(["git", "--no-optional-locks", *args], cwd=root, check=True,
                          capture_output=True, timeout=30).stdout.decode("utf-8")


def changes(root, base):
    # 暂存后又在工作区还原也算变更。禁用改名合并，将原路径与新路径分别纳入核对。
    diff = ("diff", "--no-renames", "--no-ext-diff", "--no-textconv", "--ignore-submodules=none",
            "--name-only", "-z")
    queries = [(*diff, "--cached", "HEAD", "--"), (*diff, "--"),
               ("ls-files", "--others", "--exclude-standard", "-z", "--")]
    if base is not None:
        if not re.fullmatch(r"[0-9a-fA-F]{7,64}", base):
            raise ValueError
        commit = git(root, "rev-parse", "--verify", base + "^{commit}").strip()
        if not re.fullmatch(r"(?:[a-f0-9]{40}|[a-f0-9]{64})", commit) or not commit.startswith(base.lower()):
            raise ValueError
        queries.append((*diff, commit, "HEAD", "--"))
    names = set()
    for query in queries:
        rows = git(root, *query)
        if rows:
            if not rows.endswith("\0"):
                raise ValueError
            names.update(rows[:-1].split("\0"))
    return names


class Options(argparse.ArgumentParser):
    def error(self, message):
        # 参数可能包含敏感路径，不使用默认的错误回显。
        raise ValueError


def main(argv=None):
    """只输出计数。0 表示所选检查通过，1 表示路径被拒，2 表示配置或 Git 读取失败。"""
    result = dict(changed=0, allowed=0, outside=0, blocked=0, errors=0, allowlistChecked=0)
    try:
        parser = Options(add_help=False, allow_abbrev=False)
        parser.add_argument("--allow-file", type=Path, action="append")
        parser.add_argument("--base", action="append")
        args = parser.parse_args(argv)
        if any(len(v) > 1 for v in (args.base or [], args.allow_file or [])):
            raise ValueError
        if args.allow_file is None and args.base is None:
            raise ValueError
        root = Path(git(Path.cwd(), "rev-parse", "--show-toplevel").removesuffix("\n"))
        if not root.is_absolute():
            raise ValueError
        root = root.resolve(strict=True)
        allowed = set()
        if args.allow_file is not None:
            # 清单必须独立于被检查的仓库，拒绝借助符号链接指回仓库内的文件。
            source = args.allow_file[0]
            if not source.is_absolute() or source.is_relative_to(root) or source.is_symlink():
                raise ValueError
            path = source.resolve(strict=True)
            if path.is_relative_to(root) or not path.is_file():
                raise ValueError
            lines = path.read_text(encoding="utf-8").split("\n")
            if lines[-1] == "":
                lines.pop()
            allowed = set(lines)
            if not allowed or "" in allowed or len(lines) != len(allowed):
                raise ValueError
        changed = changes(root, args.base[0] if args.base else None)
        result.update(changed=len(changed), allowed=len(allowed),
                      outside=len(changed - allowed) if allowed else 0,
                      blocked=sum(blocked(p, root) for p in changed | allowed),
                      allowlistChecked=int(bool(allowed)))
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError):
        result["errors"] = 1
    print(json.dumps(result, separators=(",", ":")))
    return 2 if result["errors"] else int(bool(result["outside"] or result["blocked"]))


if __name__ == "__main__":
    raise SystemExit(main())
