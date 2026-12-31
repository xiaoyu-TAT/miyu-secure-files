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


def check_confirmations(root, tree):
    """输入缺失不能默认为最新版或全量审批。检查两端字段、可空实测值和按版本复检入口。"""
    schemas = tree["components"]["schemas"]
    java = root / "backend/src/main/java/com/miyu/backend"
    workflow = (root / "frontend/src/api/workflow.ts").read_text()
    share = schemas["ShareInput"]
    service = fields((java / "service/ShareService.java").read_text(), "Input", java=True)
    client = fields(workflow, "ShareInput")
    for name in ("expectedCurrentVersionId", "operationId"):
        spec = share["properties"][name]
        require(name in share["required"] and spec.get("type") == "string" and spec.get("format") == "uuid"
                and not spec.get("nullable") and service.get(name) == "UUID" and client.get(name) == "string",
                "share_confirmation")
    for path, method, query in (("/shares", "get", "operationId"),
                                ("/files/{fileId}/integrity-checks", "post", "versionId")):
        options = [p for p in tree["paths"][path][method]["parameters"] if p.get("name") == query]
        require(len(options) == 1 and options[0]["in"] == "query" and not options[0].get("required")
                and options[0]["schema"].get("format") == "uuid", "confirmation_query")
    decision = schemas["DecisionInput"]
    variants = {v["properties"]["decision"]["enum"][0]: v for v in decision["oneOf"]}
    scope = "expectedGrantPermissions"
    require("decision" in decision["required"] and scope in variants["APPROVE"]["required"]
            and {"required": [scope]} in variants["REJECT"]["not"]["anyOf"]
            and decision["properties"][scope] == {"$ref": "#/components/schemas/AccessPermissions"}
            and schemas["AccessPermissions"]["uniqueItems"] and schemas["AccessPermissions"]["minItems"] == 1,
            "approval_confirmation")
    service = fields((java / "pojo/vo/RequestView.java").read_text(), "RequestView", java=True)
    client = fields(workflow, "AccessRequest")
    for name in ("proposedPermissions", "grantedPermissions"):
        prop = schemas["AccessRequest"]["properties"][name]
        require(name in schemas["AccessRequest"]["required"] and prop["type"] == "array"
                and prop["items"]["enum"] == ["VIEW", "DOWNLOAD"]
                and service.get(name) == "List<String>" and client.get(name) == "string[]", "approval_receipt")
    check = schemas["IntegrityCheck"]
    require("actualSha256" in check["required"] and check["properties"]["actualSha256"].get("nullable")
            and fields(workflow, "IntegrityCheck").get("actualSha256") == "string|null", "integrity_measurement")


def check_request_notices(root, tree):
    """交接发生在授权之前。核对最小披露字段、计数类型和版本约束，实际可见范围另由隔离库验证。"""
    schemas = tree["components"]["schemas"]
    java = root / "backend/src/main/java/com/miyu/backend/pojo"
    frontend = root / "frontend/src"
    operation = tree["paths"]["/workspace/request-notices"]["get"]
    args = {p["name"]: p["schema"] for p in operation["parameters"] if p["in"] == "query"}
    response = operation["responses"]["200"]["content"]["application/json"]["schema"]
    page = schemas["RequestNoticePage"]
    require(args == {"page": {"type": "integer", "minimum": 1, "default": 1},
                     "size": {"type": "integer", "minimum": 1, "maximum": 100, "default": 5}}
            and len(operation["parameters"]) == 2
            and response == {"$ref": "#/components/schemas/RequestNoticePage"}
            and set(page["required"]) == set(page["properties"]) == {"items", "page", "size", "total"}
            and page["properties"]["items"] == {"type": "array", "items": {"$ref": "#/components/schemas/RequestNotice"}},
            "notice_pagination")
    notice = schemas["RequestNotice"]
    declared = {"fileId": "UUID", "versionId": "UUID", "ownerName": "String", "ownerCode": "String",
                "createdAt": "Instant", "previewAvailable": "boolean"}
    types = {"UUID": {"type": "string", "format": "uuid"}, "String": {"type": "string"},
             "Instant": {"type": "string", "format": "date-time"}, "boolean": {"type": "boolean"}}
    require(notice.get("additionalProperties") is False and set(notice["required"]) == set(declared)
            and notice["properties"] == {key: types[kind] for key, kind in declared.items()}
            and fields((java / "vo/RequestNotice.java").read_text(), "RequestNotice", java=True) == declared
            and fields((frontend / "api/workflow.ts").read_text(), "RequestNotice")
            == {k: types[v]["type"] for k, v in declared.items()}, "notice_fields")
    name = "availableRequests"
    count = schemas["Dashboard"]["properties"][name]
    require(name in schemas["Dashboard"]["required"] and count.get("type") == "integer"
            and count.get("format") == "int64" and count.get("minimum") == 0 and not count.get("nullable")
            and fields((java / "vo/Dashboard.java").read_text(), "Dashboard", java=True).get(name) == "long"
            and fields((frontend / "components/WorkspaceReminders.vue").read_text(), "Dashboard").get(name) == "number",
            "notice_count")
    # 普通入口没有待办版本。站内入口的提交体与缺少版本时禁止发送由浏览器场景验证。
    form = schemas["AccessRequestInput"]
    name = "noticeVersionId"
    prop = form["properties"][name]
    require(name not in form["required"] and prop.get("type") == "string" and prop.get("format") == "uuid"
            and fields((java / "dto/AccessInput.java").read_text(), "AccessInput", java=True).get(name)
            in ("UUID", "java.util.UUID"), "notice_version")


def check_enterprise(root, tree):
    """企业流程核对三方字段。敏感确认和只读投影须完整，不能凭页面提示推断服务端状态。"""
    schema = tree["components"]["schemas"]
    java = root / "backend/src/main/java/com/miyu/backend"
    frontend = root / "frontend/src"
    for name, client, api in (
            ("FileReview", "FileReview", "shareReviews"), ("InvitationNotice", "InvitationNotice", "shareReviews"),
            ("Retention", "Retention", "fileLifecycle"), ("ArchivedFile", "ArchivedFile", "fileLifecycle"),
            ("Alert", "SecurityAlert", "workflow")):
        record = fields((java / ("pojo/vo/" + client + ".java")).read_text(), client, java=True)
        ui = fields((frontend / ("api/" + api + ".ts")).read_text(), client)
        definition = schema[name]
        require(record.keys() == ui.keys() == definition["properties"].keys() == set(definition["required"]),
                "enterprise_fields_" + client)
        for key, kind in record.items():
            base = {"UUID": "string", "String": "string", "Instant": "string", "Integer": "number",
                    "int": "number", "long": "number", "boolean": "boolean", "List<User>": "User[]", "User": "User"}[kind]
            if key in ("securityLevel", "targetLevel"):
                base = "SecurityLevel"
            if key == "permission":
                base = "SharePermission"
            if (key in ("kind", "status") and client == "FileReview") or key == "destructionStatus":
                base = "|".join("'" + part + "'" for part in definition["properties"][key]["enum"])
            if key == "status" and client == "SecurityAlert":
                base = "AlertState"
            nullable = definition["properties"][key].get("nullable", False)
            require(ui[key] == base + ("|null" if nullable else ""), "enterprise_type_" + client + "_" + key)
    for name in ("FileReview", "InvitationNotice", "LevelAdvice", "ResearchLevelPreview", "Retention", "ArchivedFile"):
        require(not ({"accessTicket", "password", "passwordHash", "url", "linkToken", "storageKey", "text"}
                     & schema[name]["properties"].keys()), "enterprise_private_" + name)
    review_source = (java / "service/FileReviewService.java").read_text()
    for name, record in (("LevelReviewInput", "LevelProposal"), ("ShareReviewInput", "ShareProposal"),
                         ("FileReviewDecision", "Decision")):
        require(fields(review_source, record, java=True).keys() == schema[name]["properties"].keys(), "review_input_" + name)
    require(set(schema["LevelReviewInput"]["required"]) == {"expectedCurrentVersionId", "expectedSecurityLevel",
            "operationId", "targetLevel", "reason"} == fields((frontend / "api/fileLifecycle.ts").read_text(),
                                                             "LevelReviewInput").keys(), "expected_level")
    require(set(schema["FileReviewDecision"]["required"]) == {"decision", "expectedCurrentVersionId"}
            and "inviteeIds" not in schema["FileReviewDecision"]["properties"], "review_decision")
    require(set(schema["RetentionInput"]["required"]) == {"expectedCurrentVersionId", "retentionUntil", "revision"}
            and schema["RetentionInput"]["properties"]["retentionUntil"].get("nullable") is True, "retention_revision")
    for name in ("VersionUpload", "VersionRestore"):
        require({"expectedSecurityLevel", "expectedCurrentVersionId", "confirmedSecurityLevel"}
                <= schema[name]["properties"].keys(), "version_level_" + name)
    version_form = re.sub(r"\s+", "", without_comments((frontend / "components/FileVersions.vue").read_text()))
    require("body.set('expectedSecurityLevel',expectedSecurityLevel)" in version_form
            and "expectedCurrentVersionId,expectedSecurityLevel,confirmedSecurityLevel," in version_form,
            "version_level_client")
    classifier = (java / "ai/classification/ContentClassifier.java").read_text()
    require(set(schema["LevelAdvice"]["required"]) == fields(classifier, "Assessment", java=True).keys()
            and schema["LevelAdvice"]["properties"]["confidence"].get("nullable") is True, "level_result")
    # 原评估仍是完整的五个必填字段。只有试用附加项允许在关闭时整项省略。
    advice = (java / "ai/classification/FileLevelAdvice.java").read_text()
    preview = schema["ResearchLevelPreview"]
    omit = "@JsonInclude(JsonInclude.Include.NON_NULL) ResearchPreview researchPreview"
    require(omit in advice and fields(advice.replace(omit, "ResearchPreview researchPreview"),
            "FileLevelAdvice", java=True).keys() == schema["LevelAdvice"]["properties"].keys()
            and schema["LevelAdvice"]["properties"]["researchPreview"]["$ref"] ==
            "#/components/schemas/ResearchLevelPreview", "preview_optional")
    require(fields(advice, "ResearchPreview", java=True).keys() == set(preview["required"]) ==
            preview["properties"].keys() == {"status", "suggestedSecurityLevel", "reasonCodes", "modelVersion"}
            and preview["properties"]["modelVersion"]["enum"] == ["miyu-qwen-r2-preview"]
            and preview["additionalProperties"] is False, "preview_fields")
    require("fileReviewId" in schema["AuditEvent"]["required"]
            and schema["AuditEvent"]["properties"]["fileReviewId"].get("nullable") is True
            and "fileReviewId" in fields((java / "pojo/vo/AuditView.java").read_text(), "AuditView", java=True)
            and fields((frontend / "api/workflow.ts").read_text(), "Audit").get("fileReviewId") == "string|null",
            "audit_review_id")
    counters = {"pendingAiReviews", "pendingDestructions", "pendingFileReviews", "reviewUpdates", "receivedShares"}
    response = fields((java / "pojo/vo/Dashboard.java").read_text(), "Dashboard", java=True)
    screen = fields((frontend / "components/WorkspaceReminders.vue").read_text(), "Dashboard")
    require(counters <= set(schema["Dashboard"]["required"])
            and all(response.get(key) == "long" and screen.get(key) == "number" for key in counters), "enterprise_counts")


def check_hybrid(root, tree):
    """运行前检查数据最小化、二次确认及云端意愿字段。测试中还需实际核对不同身份的响应与出站次数。"""
    schemas = tree["components"]["schemas"]
    java = root / "backend/src/main/java/com/miyu/backend"
    src = root / "frontend/src"
    dtos = (java / "search/EnterpriseModels.java").read_text()
    web = (src / "api/enterpriseSearch.ts").read_text()
    form = (src / "api/aiReviews.ts").read_text()
    for name, record in (("EnterpriseQuestion","Question"),("SearchReference","Reference"),
                         ("EnterpriseSource","Source"),("EnterpriseResult","Result"),("SearchState","State"),
                         ("RebuildIndex","Rebuild"),("AiProposal","Proposal"),("AiReview","Review"),
                         ("AiDecision","Decision")):
        definition = schemas[name]
        actual = fields(dtos,record,java=True)
        require(actual.keys() == definition["properties"].keys(), "search_fields_" + name)
        if name in {"EnterpriseQuestion","EnterpriseSource","EnterpriseResult"}:
            client = fields(web, "Search" + ("Question" if record == "Question" else record))
            require({key.rstrip("?") for key in client} == actual.keys(), "search_client_" + record)
        if name in {"SearchState","AiReview"}:
            # 只展开受控的公共字段集。审批单将 generation 从可空收紧为必有。
            tag = "IndexState" if name == "SearchState" else name
            suffix = fields(form.replace("interface "+tag+" extends Basis","interface "+tag),tag)
            combined = {**fields(form,"Basis"), **suffix}
            require(combined.keys() == actual.keys(), "search_client_" + tag)
            if name == "AiReview":
                require(combined["generation"]=="string", "ai_review_binding")
        if name in {"EnterpriseSource","SearchReference","AiProposal","AiDecision","RebuildIndex"}:
            expected = set(actual) - ({"reason"} if name=="AiDecision" else set())
            require(set(definition["required"]) == expected, "required_" + name)
    question = schemas["EnterpriseQuestion"]
    require(question["additionalProperties"] is False and question["properties"]["cloud"]=={"type":"boolean"}
            and set(question["required"]) == {"question","scope"}
            and fields(web, "SearchQuestion").get("cloud")=="boolean", "search_consent")
    receipt = schemas["EnterpriseResult"]
    require({"route","attempt","reason","sources","citations","scopeCount","searchableCount"} == set(receipt["required"])
            and receipt["properties"]["attempt"]["enum"] == ["NONE","QUESTION","CONTEXT"]
            and fields(web, "SearchResult").get("attempt")=="CloudAttempt", "search_receipt")
    # 同一份审批须精确绑定文件、版本、分段和处理规则，不允许仅凭旧页面勾选直接覆盖新规则。
    policy = re.search(r'\bPOLICY\s*=\s*"([a-z0-9.-]+)"',dtos)
    require(policy and ("const knownPolicy = '" + policy[1] + "'") in form, "ai_policy")
    require(set(schemas["DestructionProposal"]["required"]) == {"expectedCurrentVersionId","expectedVersionCount",
                "expectedTotalBytes","operationId","reason"}, "destruction_confirmation")
    require(fields((java / "pojo/vo/DestructionReview.java").read_text(),"DestructionReview",java=True).keys()
            == schemas["DestructionReview"]["properties"].keys(), "destruction_fields")
    # 申请人和审批人用不同标识核对回执。不能让互斥查询参数或脱敏后的空值在契约里消失。
    query = {p["name"]: p for p in tree["paths"]["/destruction-reviews"]["get"]["parameters"]}
    require(set(query) == {"fileId", "reviewId", "operationId", "scope", "page", "size"}
            and query["scope"]["required"] is True
            and set(query["scope"]["schema"]["enum"]) == {"PENDING","MINE","SUBMITTED","DECIDED"}
            and all(query[key]["required"] is False and query[key]["in"]=="query"
                    and query[key]["schema"]=={"type":"string","format":"uuid"}
                    for key in ("reviewId","operationId","fileId")), "destruction_receipt_lookup")
    disposal = schemas["DestructionReview"]
    require(all(key in disposal["required"] and disposal["properties"][key]["nullable"] is True
                and disposal["properties"][key]["format"]=="uuid" for key in ("operationId","decidedBy")),
            "destruction_receipt_privacy")
    for field in ("aiReviewId","destructionReviewId"):
        require(field in schemas["AuditEvent"]["required"] and schemas["AuditEvent"]["properties"][field].get("nullable")
                and fields((java / "pojo/vo/AuditView.java").read_text(), "AuditView", java=True).get(field)=="UUID"
                and fields((src / "api/workflow.ts").read_text(), "Audit").get(field)=="string|null", "audit_processing_id")
    for field in ("endingAiRequests","endingAiApprovals"):
        require(field in schemas["WorkspacePolicyImpact"]["required"]
                and fields((src / "components/RoleSettings.vue").read_text(), "Impact").get(field)=="number"
                and re.search(r"\bint "+field+r"\b",(java / "service/RolePolicyService.java").read_text()), "ai_role_impact")
    filters = tree["paths"]["/ai-reviews"]["get"]["parameters"]
    require({p["name"] for p in filters}=={"scope","operationId","reviewId","page","size"}
            and set(next(p for p in filters if p["name"]=="scope")["schema"]["enum"])==
            {"MINE","SUBMITTED","PENDING","DECIDED"}, "review_confirmation_query")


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
    check_confirmations(root, tree)
    check_request_notices(root, tree)
    check_enterprise(root, tree)
    check_hybrid(root, tree)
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
