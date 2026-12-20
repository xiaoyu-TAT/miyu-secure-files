#!/usr/bin/env python3
"""比对当前 Spring 控制器、已接入操作表与 OpenAPI。只读取项目源码和本地契约。

在 Mac 上复用系统 Ruby 的 YAML 安全读取，无须向在线服务上传接口文件。
只识别本项目当前采用的控制器注解和 BASE 常量形式。新增注解形式时须同步更新提取逻辑。
"""
import json
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[3]
SOURCE = ROOT / "backend/src/main/java/com/miyu/backend"


def check_refs(tree, node):
    """逐个解析局部引用。拒绝外部文档及找不到的键，不尝试发出请求。"""
    if isinstance(node, list):
        return sum(check_refs(tree, v) for v in node)
    if not isinstance(node, dict):
        return 0
    if "$ref" in node:
        if not node["$ref"].startswith("#/"):
            raise ValueError("local_refs_only")
        target = tree
        for key in node["$ref"][2:].split("/"):
            target = target[key.replace("~1", "/").replace("~0", "~")]
    return int("$ref" in node) + sum(check_refs(tree, v) for v in node.values())


def routes():
    """从实际注解读取方法与路径，知识库路径取源码中的唯一范围。"""
    scope = (SOURCE / "ai/campus/HutbKnowledgeStore.java").read_text(encoding="utf-8")
    catalog = re.search(r'String SCOPE = "([^"]+)"', scope).group(1)
    result = set()
    for file in (SOURCE / "controller").glob("*.java"):
        code = file.read_text(encoding="utf-8")
        group = re.search(r'@RequestMapping\("/api/v1(.*?)"\)', code)
        if not group:
            continue
        for verb, expr in re.findall(r'@(Get|Post|Patch|Put|Delete)Mapping(?:\(([^\n)]*)\))?', code):
            tail = re.search(r'"([^"]+)"', expr)
            base = group[1] + ("/" + catalog if "BASE +" in expr else "")
            request = verb.upper() + " " + base + (tail[1] if tail else "")
            if request in result:
                raise ValueError("duplicate_route")
            result.add(request)
    return result


def check():
    """已实现路径与前端表双向对齐，规划项不得混入。保留统计以便与上批对照。"""
    parser = 'puts JSON.generate(YAML.safe_load(File.read(ARGV.fetch(0)), aliases: true))'
    tree = json.loads(subprocess.check_output(
        ["ruby", "-ryaml", "-rjson", "-e", parser, str(ROOT / "docs/openapi.yaml")],
        stderr=subprocess.DEVNULL))
    text = (ROOT / "docs/api-contract.md").read_text(encoding="utf-8")
    table = text.split("### 协作提醒")[0]
    active, planned = {}, {}
    for path, entry in tree["paths"].items():
        for method, spec in entry.items():
            if method in ("get", "put", "post", "patch", "delete", "head", "options", "trace"):
                target = planned if spec.get("x-implementation-status") == "planned" else active
                target[method.upper() + " " + path] = spec["operationId"]
    if len({*active.values(), *planned.values()}) != len(active) + len(planned):
        raise ValueError("duplicate_operation")
    actual = routes()
    report = dict(version=tree["info"]["version"], total=len(active) + len(planned),
                  refs=check_refs(tree, tree), controllerPaths=len(actual), planned=len(planned),
                  implemented=len(active), missingInJava=sorted(set(active) - actual),
                  missingInYAML=sorted(actual - set(active)),
                  missingInDocument=[v for v in active.values() if f"`{v}`" not in table],
                  plannedInTable=[v for v in planned.values() if f"`{v}`" in table])
    if (not actual or report["version"] not in text or f"{len(active)} 项" not in table
            or "advisor" in tree["components"]["schemas"]["KnowledgeScope"]["required"]
            or any(value for value in report.values() if isinstance(value, list))):
        raise ValueError("contract_mismatch")
    return report


if __name__ == "__main__":
    try:
        print(json.dumps(check(), indent=2, ensure_ascii=False))
    except (OSError, KeyError, ValueError, AttributeError, subprocess.CalledProcessError):
        sys.exit("接口路径、实现状态、操作表或本地引用不一致，请检查 Ruby 环境和契约。")
