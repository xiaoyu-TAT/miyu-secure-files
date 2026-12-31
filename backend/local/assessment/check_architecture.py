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
    "GET /workspace/archives/{fileId}/download":
        ("ArchiveController.java", "downloads.download(LocalWebConfiguration.call(request),fileId,versionId)"),
    "POST /files/{fileId}/destruction-reviews":
        ("ArchiveController.java", "reviews.submit(LocalWebConfiguration.call(request),fileId,id(body,\"operationId\"),scope(body),reason(body))"),
    "GET /destruction-reviews":
        ("ArchiveController.java", "reviews.list(LocalWebConfiguration.call(request),scope,fileId,operationId,reviewId,page,size)"),
    "POST /destruction-reviews/{id}/decisions":
        ("ArchiveController.java", "reviews.decide(call,id,true,scope(body),null)"),
    "POST /destruction-reviews/{id}/retries":
        ("ArchiveController.java", "reviews.retry(LocalWebConfiguration.call(request),id,"),
    "POST /enterprise-search/query":
        ("EnterpriseSearchController.java", "search.query(LocalWebConfiguration.call(request),input)"),
    "POST /enterprise-search/sources/resolve":
        ("EnterpriseSearchController.java", "search.resolve(LocalWebConfiguration.call(request),input)"),
    "GET /files/{fileId}/index-status":
        ("EnterpriseSearchController.java", "processing.state(LocalWebConfiguration.call(request),fileId)"),
    "POST /files/{fileId}/index-rebuilds":
        ("EnterpriseSearchController.java", "processing.rebuild(LocalWebConfiguration.call(request),fileId,input)"),
    "POST /files/{fileId}/ai-reviews":
        ("EnterpriseSearchController.java", "processing.propose(LocalWebConfiguration.call(request),fileId,input)"),
    "GET /ai-reviews":
        ("EnterpriseSearchController.java", "processing.list(LocalWebConfiguration.call(request),scope,reviewId,operationId,page,size)"),
    "POST /ai-reviews/{id}/decisions":
        ("EnterpriseSearchController.java", "processing.decide(LocalWebConfiguration.call(request),id,input)"),
    "DELETE /ai-reviews/{id}":
        ("EnterpriseSearchController.java", "processing.withdraw(LocalWebConfiguration.call(request),id)"),
    "POST /file-level-advice": ("ClassificationController.java", "classification.assess(LocalWebConfiguration.call(request),"),
    "POST /share-reviews": ("FileReviewController.java", "service.propose(LocalWebConfiguration.call(request),input)"),
    "POST /files/{fileId}/classification-reviews":
        ("FileReviewController.java", "service.lower(LocalWebConfiguration.call(request),fileId,input)"),
    "GET /file-reviews": ("FileReviewController.java", "service.list(LocalWebConfiguration.call(request),scope,operationId,reviewId,page,size)"),
    "POST /file-reviews/{reviewId}/decisions":
        ("FileReviewController.java", "service.decide(LocalWebConfiguration.call(request),reviewId,input)"),
    "DELETE /file-reviews/{reviewId}":
        ("FileReviewController.java", "service.withdraw(LocalWebConfiguration.call(request),reviewId)"),
    "GET /workspace/invitations": ("WorkspaceController.java", "service.invitations(LocalWebConfiguration.call(request),page,size)"),
    "GET /files/{fileId}/retention": ("RetentionController.java", "plans.current(LocalWebConfiguration.call(request),fileId)"),
    "PUT /files/{fileId}/retention": ("RetentionController.java", "plans.set(LocalWebConfiguration.call(request),fileId,version,"),
    "GET /workspace/archives": ("RetentionController.java", "plans.archives(LocalWebConfiguration.call(request),page,size)"),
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
    ("service/ArchiveDownloadService.java", "download"):
        ("users.lockForAuthorization(", "archives.lock(", "archive.version().equals(", "archives.blocksReading(",
         "integrity.read(", "access.auditRead("),
    ("repository/DestructionRepository.java", "blocksReading"):
        ("outstanding(file)", '!"PENDING".equals(status)', ".isPresent()"),
    ("service/DestructionService.java", "lock"):
        ("access.requirePermission(", "owner", "people.lockPeople(", "access.requirePermission(",
         "reviews.lock(", "reviews.locked("),
    ("service/DestructionService.java", "decide"):
        ("lock(", "confirmation.require(", "reviews.decide(", "receipt("),
    ("search/SearchWorker.java", "load"):
        ("files.findLockedFile(", "catalog.current(", "row.approved()", "integrity.read("),
    ("search/SearchWorker.java", "vectorize"):
        ("load(file,true)", "eligible(", "Redaction.maskParts(", "stillApproved(", "transport.embed(",
         "archive.seal(", "locked(", "permitted(", "install("),
    ("search/AiProcessing.java", "decide"):
        ("users.actor(", "old.applicantId()", "users.lockForAuthorization(", "check(", "files.findLockedFile(",
         "catalog.current(", "matches(", "life.record("),
    ("search/AiProcessing.java", "withdraw"):
        ("check(", "old.applicantId()", "lock(", "life.invalidate(", "life.queue("),
    ("search/EnterpriseSearch.java", "query"):
        ("validate(", "snapshot(", "route(", "assisted(", "match(", "finish("),
    ("search/EnterpriseSearch.java", "assisted"):
        ("Redaction.mask(", "gate.getAsBoolean()", "model.embed(", "match(", "gate.getAsBoolean()",
         "model.select(", "finish("),
    ("search/EnterpriseSearch.java", "finish"):
        ("users.lockForAuthorization(", "files.findLockedFile(", "catalog.scope(", "route(", "snippet(", "life.record("),
    ("search/EnterpriseSearch.java", "resolve"):
        ("users.lockForAuthorization(", "files.findLockedFile(", "catalog.one(", "input.versionId().equals(",
         "input.generation().equals(", "snippet(", "life.record("),
    ("search/ProviderExchange.java", "post"):
        ("configured()", "authorized.getAsBoolean()", "client.sendAsync("),
    ("service/impl/FileServiceImpl.java", "upload"):
        ("access.requireUploadActor(", "uploadPolicy.check(", "users.lockOwner(", "access.requireUploadActor(",
         "files.usedBytes(", "levels.check(", "storage.writeInTransaction(", "files.insert(", "levels.record("),
    ("service/ShareIssuance.java", "validate"):
        ("shares.lockPeople(", "shares.findFile(", "authority.continuous(", "requireUnused(", "input.expectedCurrentVersionId()",
         "target.allowed(", "review!=confidential", "credentials.encode(", "target.allowed(checked)", "authority.continuous("),
    ("service/ShareIssuance.java", "approve"):
        ("review.invitees()", "recipients.contains(call.actorId())", "authority.continuous(", "review.expiresAt()", "register("),
    ("service/FileReviewService.java", "lock"):
        ("shares.lockPeople(", "access.requirePermission(", "shares.findFile(", "reviews.read(id,true,",
         "applicant.equals(call.actorId())", "current.invitees()", '"SELF_APPROVAL_FORBIDDEN"', '"REQUEST_DECIDED"'),
    ("service/FileReviewService.java", "decide"):
        ("lock(call,id,false)", "request.versionId().equals(input.expectedCurrentVersionId())",
         "request.securityLevel().equals(", "users.active(", "issuance.approve(", "reviews.setLevel("),
    ("service/FileReviewService.java", "lower"):
        ("users.lockOwner(", "access.requirePermission(", "access.lockedFile(", "file.info().owner()",
         "input.expectedSecurityLevel().equals(", "reviews.proposeLevel("),
    ("service/RetentionService.java", "set"):
        ("users.lockOwner(", "access.requirePermission(", "plans.read(", "existing.revision()", "plans.set("),
    ("service/RetentionService.java", "archive"):
        ("users.lockOwner(", "plans.read(", "retentionUntil()", "checks.supersedeOnArchive(", "closure.end(", "plans.archive("),
    ("service/impl/ShareServiceImpl.java", "redeem"):
        ("linked(", "checkRecipient(", "credentials.passwordMatches(", "time.now()", "checkRecipient(",
         "locked.file().retentionUntil()", "shares.issueTicket("),
    ("service/impl/FileServiceImpl.java", "readContent"):
        ("users.lockForAuthorization(", "access.lockedFile(", "access.checkRead(", "requireCurrent(", "integrity.read("),
    ("service/impl/LifecycleServiceImpl.java", "download"):
        ("users.lockForAuthorization(", "access.lockedFile(", "access.checkRead(", "history.belongs(", "integrity.read("),
    ("service/impl/LifecycleServiceImpl.java", "write"):
        ("access.requireUploadActor(", "users.lockOwner(", "access.requireUploadActor(", "workspace.owned(",
         "expectedLevel.equals(file.level())", "history.belongs(", "integrity.read(", "levels.check(", "closure.end("),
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
    # 普通与归档任务各走各的持锁前置检查，最终共用实测方法。三段分别登记，不能互相替代。
    ("service/impl/IntegrityServiceImpl.java", "process"):
        ("tasks.assignment(", "first.archiveSnapshot()!=null", "processArchive(", "files.findLockedFile(",
         "tasks.lockIfDue(", "pending.get().historical()", "measure(task,actor,now)"),
    ("service/impl/IntegrityServiceImpl.java", "processArchive"):
        ("users.lockOwner(", "archives.lock(", "tasks.lockIfDue(", "users.active(", "users.canReceiveGrant(",
         "snapshot.equals(archive.get().archivedAt())", "snapshot.equals(task.archiveSnapshot())",
         "archive.get().version().equals(task.version())", "archives.blocksReading(", "measure(tasks.get("),
    ("service/impl/IntegrityServiceImpl.java", "measure"):
        ("files.contentVersion(", "storage.read(", "metadata,measurement)", "tasks.finish(", "measurement.actualSha256()", "tasks.audit("),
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
            if route == "POST /destruction-reviews/{id}/decisions":
                require("reviews.decide(call,id,false,null,reason(body))" in body(method)
                        and "call=LocalWebConfiguration.call(request)" in body(method), "destruction_decision_binding")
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
