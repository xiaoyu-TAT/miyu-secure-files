#!/usr/bin/env python3
"""检查密屿现有源码结构中的权限入口、存储读取和浏览器请求边界。

先核对控制器层和已登记的交付路径，再检查读取前的服务调用，最后检查前端。只读源文件。
此处只判断声明、调用位置和先后，不能证明分支可达或授权结果。实际行为仍由隔离测试验收。
"""
import json
from pathlib import Path
import re
import sys

from check_contract import ROOT, SUMMARY, require, routes, without_comments


# 二进制交付、审计导出、成员汇总和知识库引用均须逐条登记。动作参数区分预览与下载。
# 带会话的分享读取通过私有 content 统一转发，不能把临时凭证误作直接权限。
ENTRY_POINTS = {
    "GET /files/{fileId}/preview": ("FileController.java", "files.readContent(LocalWebConfiguration.call(request),fileId,false,"),
    "GET /files/{fileId}/download": ("FileController.java", "files.readContent(LocalWebConfiguration.call(request),fileId,true,"),
    "GET /files/{fileId}/versions/{versionId}/download": ("LifecycleController.java", "service.download(LocalWebConfiguration.call(request),fileId,versionId)"),
    "GET /public/shares/{linkToken}/preview": ("ShareController.java", "content(linkToken,ticket,false,page,request)"),
    "GET /public/shares/{linkToken}/download": ("ShareController.java", "content(linkToken,ticket,true,1,request)"),
    "GET /audit-events/export": ("AuditController.java", "audits.export(LocalWebConfiguration.call(request),"),
    "GET " + SUMMARY: ("FileAccessSummaryController.java", "summaries.read(LocalWebConfiguration.call(request),fileId,subjectId)"),
    "POST /knowledge-bases/hutb-public/questions": ("HutbKnowledgeController.java", "service.ask(subject(request),question(input),localOnly)"),
    "GET /knowledge-bases/hutb-public/sources/{documentId}/versions/{versionId}":
        ("HutbKnowledgeController.java", "store.detail(subject(request),documentId,versionId)"),
}

# 同一方法内按序出现的必要调用。恢复版本也是读取原件的入口，须单独验证所有权和版本归属。
STEPS = {
    ("service/impl/FileServiceImpl.java", "readContent"):
        ("access.lockedFile(", "access.checkRead(", "requireCurrent(", "integrity.read("),
    ("service/impl/LifecycleServiceImpl.java", "download"):
        ("access.lockedFile(", "access.checkRead(", "history.belongs(", "integrity.read("),
    ("service/impl/LifecycleServiceImpl.java", "write"):
        ("access.requireUploadActor(", "workspace.owned(", "history.belongs(", "integrity.read("),
    ("controller/ShareController.java", "content"):
        ("shares.content(LocalWebConfiguration.call(request),LocalWebConfiguration.identity(request).session(),",),
    ("service/impl/ShareServiceImpl.java", "content"):
        ("linked(", "checkRecipient(", "shares.validTicket(", "if(!ticketValid)", "share.download()", "readSharedContent("),
    ("service/impl/ShareServiceImpl.java", "readSharedContent"): ("integrity.read(",),
    ("service/impl/AuditServiceImpl.java", "export"): ('access.requirePermission(call,"VIEW_AUDIT","EXPORT_AUDIT")',),
    ("service/FileAccessSummaryService.java", "read"): ("access.requireAclRead(", "approvals.acl(", "invitations("),
    ("ai/campus/HutbKnowledgeStore.java", "requireRead"): ("lockSession(", "if(!member(subject))", "thrownotFound()"),
    ("ai/campus/HutbKnowledgeStore.java", "member"): ('"USE_KNOWLEDGE"', "&&repository.lockMember("),
    ("ai/campus/HutbKnowledgeStore.java", "generationEvidence"): ("requireRead(", "currentPublished("),
    ("ai/campus/HutbKnowledgeStore.java", "answer"):
        ("requireRead(", "currentPublished(", "lockSession(", "if(current.isEmpty())", "verified.document().facts()"),
    ("ai/campus/HutbKnowledgeStore.java", "detail"):
        ("requireRead(", "currentPublished(", "lockSession(", "returnnewDetail("),
    ("service/impl/IntegrityServiceImpl.java", "read"): ("content.integrity()", "storage.read("),
    ("service/impl/IntegrityServiceImpl.java", "process"): ("files.findLockedFile(", "tasks.lockIfDue(", "storage.read("),
}


def compact(source):
    return re.sub(r"\s+", "", source)


def body(code):
    """取一个方法体，忽略字符串里的花括号，不让下一方法的校验替代本方法的校验。"""
    depth = 0
    for token in re.finditer(r'""".*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|[{}]', code, re.S):
        if token[0] == "{":
            if not depth:
                start = token.end()
            depth += 1
        elif token[0] == "}":
            depth -= 1
            if not depth:
                return compact(code[start:token.start()])
    raise ValueError("method_body")


def controllers(source, files):
    """只允许上传格式策略作为控制层存储依赖。仓储、直接 JDBC 与私有原件访问交给业务层。"""
    forbidden = re.compile(r"\.repository\.|\.storage\.(?!UploadPolicy\b)|\b(?:\w*Repository|PrivateFileStorage|"
                           r"JdbcClient|JdbcTemplate|DataSource|EntityManager)\b|org\.springframework\.jdbc\.|java\.sql\.")
    for path, code in files.items():
        if re.search(r"@(?:Rest)?Controller\b", code):
            require(path.startswith("controller/"), "controller_package")
        if path.startswith("controller/"):
            require(not forbidden.search(compact_imports(code)), "controller_dependency_" + Path(path).stem)
    actions = routes(source)
    registered = set()
    for route, (filename, method) in actions.items():
        declaration = compact(method.split("{", 1)[0])
        if (re.search(r"(?:byte\[\]|Resource|StreamingResponseBody|FilePayload)", declaration)
                or route.endswith(("/download", "/access-summary", "/questions"))
                or (route.startswith("GET ") and (route.endswith("/preview") or "/sources/" in route))):
            require(route in ENTRY_POINTS, "unregistered_delivery_" + Path(filename).stem)
        if route in ENTRY_POINTS:
            owner, call = ENTRY_POINTS[route]
            require(filename == owner and call in body(method), "delivery_binding_" + Path(owner).stem)
            registered.add(route)
    require(registered == ENTRY_POINTS.keys(), "missing_delivery")
    return len(registered)


def compact_imports(code):
    """只折叠限定名的点号空白，保留类型边界供扫描。"""
    return re.sub(r"\s*\.\s*", ".", code)


def service_checks(files):
    """按声明定位同名重载中实际读原件的方法，登记的读操作数量须与全项目匹配。"""
    for (path, name), steps in STEPS.items():
        methods = re.finditer(r"(?m)^[ \t]*(?:(?:private|public|protected)\s+)?[\w<>\[\].]+\s+" +
                              name + r"\s*\([^()]*\)\s*\{", files[path])
        matches = [body(files[path][m.end() - 1:]) for m in methods]
        rule = "authorization_" + Path(path).stem + "_" + name
        require(sum(1 for method in matches if in_order(method, steps)) == 1, rule)
    for path, code in files.items():
        # 除固定变量名，还检查构造器或字段中实际声明的接收者，防止新建读取入口漏登记。
        for kind, alias in (("PrivateFileStorage", "storage"), ("IntegrityService", "integrity")):
            names = {alias, *re.findall(r"\b" + kind + r"(?:Impl)?\s+(\w+)\b", code)}
            reads = sum(len(re.findall(r"\b" + name + r"\s*(?:\.\s*read\s*\(|::\s*read\b)", code))
                        for name in names)
            permitted = sum(alias + ".read(" in steps for (owner, _), steps in STEPS.items() if path == owner)
            require(reads == permitted, "unregistered_read_" + Path(path).stem)


def in_order(method, steps):
    start = 0
    for step in steps:
        index = method.find(step, start)
        if index == -1:
            return False
        start = index + len(step)
    return True


def frontend_checks(directory):
    """业务请求统一经过 workflow，健康检查仅可无凭据请求固定端点。构建及浏览器夹具不在业务源码内。"""
    allowed = {"api/workflow.ts": "fetch(`/api/v1${path}`,", "api/health.ts": "fetch(healthEndpoint,"}
    seen = set()
    for file in directory.rglob("*"):
        if file.suffix not in (".vue", ".ts", ".js", ".tsx", ".jsx", ".mjs"):
            continue
        path = file.relative_to(directory).as_posix()
        code = without_comments(file.read_text(encoding="utf-8"))
        flat = compact(code)
        if path in allowed:
            require(flat.count(allowed[path]) == 1, "request_adapter")
            if path == "api/health.ts":
                require("healthEndpoint='/actuator/health'" in flat and "credentials:'omit'" in flat, "health_target")
            else:
                require("credentials:'same-origin'" in flat, "workflow_credentials")
            seen.add(path)
            flat = flat.replace(allowed[path], "")
        require(not re.search(r"(?:fetch\(|XMLHttpRequest\b|sendBeacon\(|/api/v1\b)", flat)
                and not re.search(r"\baxios\b", code),
                "frontend_request_" + file.stem)
    require(seen == allowed.keys(), "missing_request_adapter")


def check(root=ROOT):
    source = root / "backend/src/main/java/com/miyu/backend"
    files = {p.relative_to(source).as_posix(): without_comments(p.read_text(encoding="utf-8"))
             for p in sorted(source.rglob("*.java"))}
    entries = controllers(source, files)
    service_checks(files)
    frontend_checks(root / "frontend/src")
    return {"permissionEntries": entries, "serviceMethods": len(STEPS), "javaSources": len(files)}


if __name__ == "__main__":
    try:
        print(json.dumps(check(), ensure_ascii=False))
    except ValueError as error:
        sys.exit("架构检查失败 " + str(error))
    except (KeyError, AttributeError, OSError):
        sys.exit("架构检查缺少源码或权限入口，未通过。")
