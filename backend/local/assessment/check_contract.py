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


def without_comments(source):
    """保留引号内的路径、枚举及换行，避免注释中的旧声明被登记为真实接口。"""
    tokens = r'''""".*?"""|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`(?:\\.|[^`\\])*`|//[^\n]*|/\*.*?\*/'''
    return re.sub(tokens, lambda m: " " if m[0].startswith("/") else m[0], source, flags=re.S)


def routes(source=SOURCE):
    """返回操作到控制器及方法声明的映射。仅支持本项目使用的注解形式，新增写法须先补提取测试。"""
    scope = (source / "ai/campus/HutbKnowledgeStore.java").read_text(encoding="utf-8")
    catalog = re.search(r'String SCOPE = "([^"]+)"', without_comments(scope)).group(1)
    result = {}
    for file in sorted((source / "controller").rglob("*.java")):
        code = without_comments(file.read_text(encoding="utf-8"))
        group = re.search(r'@RequestMapping\s*\(\s*"/api/v1([^"]*)"\s*\)', code)
        if not group:
            if "/api/v1" in code or ("@RestController" in code and file.name != "WorkspaceEntry.java"):
                raise ValueError("unsupported_controller_mapping")
            continue
        if code.count("@RequestMapping") != 1:
            raise ValueError("unsupported_method_mapping")
        actions = re.finditer(r'@(Get|Post|Patch|Put|Delete)Mapping\b(?:\s*\(([^)]*)\))?', code)
        for action in actions:
            verb, expr = action.groups()
            path = ""
            if expr is not None:
                target = re.fullmatch(r'\s*(?:path\s*=\s*)?(BASE\s*\+\s*)?"([^"]+)"\s*'
                                      r'(?:,\s*consumes\s*=\s*MediaType\.\w+)?\s*', expr)
                if not target:
                    raise ValueError("unsupported_route")
                path = ("/" + catalog if target[1] else "") + target[2]
            request = verb.upper() + " " + group[1] + path
            if request in result:
                raise ValueError("duplicate_route")
            result[request] = (file.name, code[action.end():])
    return result


SUMMARY = "/files/{fileId}/access-summary"


def require(condition, code):
    """拒绝不受支持的契约。错误只包含固定的规则名，不输出接口样例或项目正文。"""
    if not condition:
        raise ValueError(code)


def fields(source, name, *, java=False):
    """提取当前 Java record 或 TypeScript interface 字段。新语法和重复字段要求人工核对。"""
    pattern = (r"\brecord\s+" + name + r"\s*\(([^()]*)\)" if java
               else r"\binterface\s+" + name + r"\s*\{([^{}]*)\}")
    matches = re.findall(pattern, without_comments(source))
    require(len(matches) == 1, "declaration_" + name)
    result = {}
    for entry in re.split("," if java else r"[;\n]", matches[0]):
        if not entry.strip():
            continue
        if java:
            kind, key = entry.strip().rsplit(None, 1)
        else:
            key, kind = entry.split(":", 1)
            key = key.strip()
        require(key not in result, "duplicate_field_" + name)
        result[key] = re.sub(r"\s+", "", kind).replace('"', "'")
    return result


def check_summary(root, tree, actions):
    """用实际汇总接口核对输入、错误集合和两层响应，避免仅靠路径相等判断可用。

    汇总和邀请是完整的管理端视图，新增字段需先核对其披露范围。复用的 ACL 在前端是
    已声明的子集，不能要求组件读取授权列表的全部后台属性。序列化及权限行为由 MockMvc 复验。
    """
    operation = tree["paths"][SUMMARY]["get"]
    params = operation["parameters"]
    require(len(params) == 2 and {(p["in"], p["name"]) for p in params} ==
            {("path", "fileId"), ("query", "subjectId")} and all(
                p.get("required") is True and p["schema"] == {"type": "string", "format": "uuid"}
                for p in params), "summary_parameters")
    responses = operation["responses"]
    require(set(responses) == {"200", "400", "401", "403", "404", "500"}
            and responses["200"]["content"]["application/json"]["schema"].get("$ref") ==
            "#/components/schemas/FileAccessSummary" and all(
                responses[s].get("$ref") == "#/components/responses/Error" + s
                for s in responses if s != "200"), "summary_responses")
    handler = actions["GET " + SUMMARY][1].split("{", 1)[0]
    require(re.search(r"\bFileAccessSummary\s+\w+\s*\(\s*@PathVariable\s+UUID\s+fileId\s*,"
                      r"\s*@RequestParam\s+UUID\s+subjectId\s*,", handler), "summary_binding")
    source = root / "backend/src/main/java/com/miyu/backend"
    views = source / "pojo/vo"
    java = (views / "FileAccessSummary.java").read_text(encoding="utf-8")
    component = (root / "frontend/src/components/MemberAccessSummary.vue").read_text(encoding="utf-8")
    workflow = (root / "frontend/src/api/workflow.ts").read_text(encoding="utf-8")
    require("/access-summary?subjectId=" in without_comments(component)
            and re.search(r"\bapi\s*<Summary>\s*\(", without_comments(component)), "summary_client")
    schemas = tree["components"]["schemas"]
    summary = schemas["FileAccessSummary"]
    invitations = summary["properties"]["invitations"]
    require(invitations["type"] == "array" and not invitations.get("nullable"), "summary_invitations")
    require(summary["properties"]["directGrants"]["items"] == {"$ref": "#/components/schemas/AclEntry"},
            "summary_acl_reference")
    # 由 OpenAPI 的类型、枚举和 nullable 推导两端应有的声明，同时钉住业务要求的范围和可空时间。
    for schema, jname, tsname in [(summary, "FileAccessSummary", "Summary"),
                                  (invitations["items"], "Invitation", "Invitation")]:
        props = schema["properties"]
        require(schema["type"] == "object" and sorted(schema["required"]) == sorted(props)
                and not schema.get("nullable"), "summary_required")
        java_types, ts_types = {}, {}
        for name, spec in props.items():
            require(bool(spec.get("nullable")) == (name == "ticketUntil"), "summary_nullable")
            kind = spec["type"]
            if kind == "array":
                require(name in ("directGrants", "invitations"), "summary_array")
                direct = name == "directGrants"
                java_types[name] = "List<AclView>" if direct else "List<Invitation>"
                ts_types[name] = "Acl[]" if direct else "Invitation[]"
            else:
                require(kind in ("boolean", "string"), "summary_scalar")
                java_types[name] = ("boolean" if kind == "boolean" else
                                    {None: "String", "date-time": "Instant", "uuid": "UUID"}[spec.get("format")])
                enum = spec.get("enum")
                ts_types[name] = "|".join(map(repr, enum)) if enum else kind
                if spec.get("nullable"):
                    ts_types[name] += "|null"
        require(fields(java, jname, java=True) == java_types, "summary_java_" + jname)
        require(fields(component, tsname) == ts_types, "summary_ts_" + tsname)
    require(summary["properties"]["scope"]["enum"] == ["OWN_INVITATIONS_ONLY"]
            and invitations["items"]["properties"]["permission"]["enum"] == ["PREVIEW", "DOWNLOAD"],
            "summary_scope")
    acl = schemas["AclEntry"]
    acl_fields = fields((views / "AclView.java").read_text(encoding="utf-8"), "AclView", java=True)
    require(set(acl_fields) == set(acl["properties"]) and set(acl["required"]) == set(acl_fields) - {"inheritable"},
            "summary_acl_java")
    # 旧授权模型将标识符声明为字符串，Java 按 UUID 暴露。前端只消费其中一部分属性。
    for key, spec in acl["properties"].items():
        if "$ref" in spec:
            spec = schemas[spec["$ref"].split("/")[-1]]
        if key in ("id", "subjectId", "sourceFileId", "accessRequestId"):
            expected = "UUID"
            require(spec["type"] == "string", "summary_acl_id")
        elif spec.get("format") == "date-time":
            expected = "Instant"
        else:
            expected = {"string": "String", "object": "User", "array": "List<String>", "boolean": "boolean"}[spec["type"]]
        require(acl_fields[key] == expected, "summary_acl_java_type")
    client = fields(workflow, "Acl")
    require({"id", "subjectId", "permissions", "expiresAt", "status"} <= set(client), "summary_acl_required")
    for key, kind in client.items():
        name = key.rstrip("?")
        spec = acl["properties"][name]
        if "$ref" in spec:
            spec = schemas[spec["$ref"].split("/")[-1]]
        expected = {"string": "string", "object": "User", "array": "string[]"}[spec["type"]]
        require(kind == expected + ("|null" if spec.get("nullable") else ""), "summary_acl_ts")


def check(root=ROOT):
    """已实现路径与前端表双向对齐，规划项不得混入。保留统计以便与上批对照。"""
    parser = 'puts JSON.generate(YAML.safe_load(File.read(ARGV.fetch(0)), aliases: true))'
    tree = json.loads(subprocess.check_output(
        ["ruby", "-ryaml", "-rjson", "-e", parser, str(root / "docs/openapi.yaml")],
        stderr=subprocess.DEVNULL))
    text = (root / "docs/api-contract.md").read_text(encoding="utf-8")
    table = text.split("### 协作提醒")[0]
    active, planned = {}, {}
    for path, entry in tree["paths"].items():
        for method, spec in entry.items():
            if method in ("get", "put", "post", "patch", "delete", "head", "options", "trace"):
                target = planned if spec.get("x-implementation-status") == "planned" else active
                target[method.upper() + " " + path] = spec["operationId"]
    if len({*active.values(), *planned.values()}) != len(active) + len(planned):
        raise ValueError("duplicate_operation")
    actions = routes(root / "backend/src/main/java/com/miyu/backend")
    actual = set(actions)
    check_summary(root, tree, actions)
    report = dict(version=tree["info"]["version"], total=len(active) + len(planned),
                  refs=check_refs(tree, tree), controllerPaths=len(actual), planned=len(planned),
                  summarySchema="FileAccessSummary",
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
    except ValueError as exc:
        rule = str(exc) if re.fullmatch(r"[a-zA-Z0-9_]{1,64}", str(exc)) else "schema"
        sys.exit("契约检查失败 " + rule)
    except (OSError, KeyError, TypeError, AttributeError, subprocess.CalledProcessError):
        sys.exit("接口路径、实现状态、操作表或本地引用不一致，请检查 Ruby 环境和契约。")
