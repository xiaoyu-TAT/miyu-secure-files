#!/usr/bin/env python3
"""使用项目 CA 和合成账号验证本机业务接口。口令、Cookie 和 JWT 不输出。"""

import argparse
import base64
import concurrent.futures
import datetime
import getpass
import http.cookiejar
import io
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile


ORIGIN = os.environ.get('MIYU_HTTPS_ORIGIN', 'https://localhost:8443')
LOCAL = Path(os.environ.get('MIYU_HTTPS_DIRECTORY', Path(__file__).resolve().parents[2] / '.local' / 'https'))
if ORIGIN not in ('https://localhost:8443', 'https://localhost:18443'):
    raise ValueError('验收只访问项目的普通或答辩回环地址')


# 一个客户端对应一个测试身份，独立保存会话和 Cookie，防止跨账号验收时串用凭证。
class Client:
    # 信任当前实例的本地证书，并将 Cookie 限制在这个客户端的会话中。
    def __init__(self):
        context = ssl.create_default_context(cafile=str(LOCAL / 'ca.pem'))
        self.opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=context),
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.token = None

    # 按路径和请求类型发起同源调用。成功与拒绝都返回状态、响应体和响应头，下载时可保留原始字节。
    def send(self, path, method='GET', data=None, headers=None, raw=False, timeout=8):
        request_headers = dict(headers or {})
        if self.token:
            request_headers['Authorization'] = 'Bearer ' + self.token
        if method != 'GET':
            request_headers['Origin'] = ORIGIN
        if isinstance(data, dict):
            request_headers['Content-Type'] = 'application/json'
            data = json.dumps(data).encode()
        request = urllib.request.Request(ORIGIN + '/api/v1' + path, method=method, data=data, headers=request_headers)
        try:
            result = self.opener.open(request, timeout=timeout)
        except urllib.error.HTTPError as error:
            result = error
        with result:
            body = result.read()
            return result.status, (body if raw else json.loads(body) if body else None), result.headers

    def captcha(self, key):
        """沿用真实登录入口；图片只在临时私有目录展示，人工输入不进入输出或验收记录。"""
        try:
            with open('/dev/tty', 'r') as terminal:
                if not terminal.isatty():
                    raise OSError()
        except OSError:
            raise RuntimeError('真实接口登录需要人工填写图片验证码，请在本机交互终端执行。') from None
        challenge = expect(self.send('/auth/captcha', 'POST'), 200)
        prefix = 'data:image/png;base64,'
        check(challenge['image'].startswith(prefix), '验证码图片格式错误')
        with tempfile.TemporaryDirectory(prefix='miyu-login-') as temp:
            image = Path(temp) / '图片验证码.png'
            image.write_bytes(base64.b64decode(challenge['image'][len(prefix):], validate=True))
            viewer = 'open' if sys.platform == 'darwin' else 'xdg-open'
            subprocess.run([viewer, str(image)], check=True, stdout=subprocess.DEVNULL)
            answer = getpass.getpass(f'请读取刚打开的图片，填写 {key} 登录的 4 位验证码：')
        return {'captchaId': challenge['challengeId'], 'captchaAnswer': answer.strip()}

    # 根据演示实例选择登录标识，核对刷新 Cookie 属性后只在当前客户端保存访问凭证。
    def login(self, key, password, proof=None):
        # 验收与实际登录表单使用同样的输入；答辩实例继续使用原邮箱契约。
        campus = os.environ.get('MIYU_CAMPUS_ACCOUNTS', 'true' if ORIGIN.endswith(':8443') else 'false') == 'true'
        short_accounts = {'OWNER': 'jw', 'APPLICANT': 'js', 'ADMIN': 'sp', 'AUDITOR': 'sj', 'SUPERADMIN': 'gl'}
        login_fields = {'loginName': short_accounts[key]} if campus else {'email': key.lower() + '@miyu.example'}
        login_fields['password'] = password
        login_fields.update(proof or self.captcha(key))
        status, body, headers = self.send('/auth/login', 'POST', login_fields)
        check(status == 200, f'{key} 登录返回 {status}')
        cookie = headers.get('Set-Cookie', '')
        check(all(flag in cookie for flag in ('Secure', 'HttpOnly', 'SameSite=Lax', 'Path=/api/v1/auth')), '刷新 Cookie 属性缺失')
        self.token = body['accessToken']

    # 拼装与表单一致的多段请求。可选字段为空时不发送，以便分别验收缺失字段和实际提交。
    def upload(self, name, body, applicant=None, declared='text/plain', security_level='CONFIDENTIAL',
               classification_request=None):
        boundary = uuid.uuid4().hex
        pieces = [f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
                  f'Content-Type: {declared}\r\n\r\n'.encode(), body, b'\r\n']
        fields = {}
        if security_level is not None:
            fields['securityLevel'] = security_level
        if classification_request:
            fields['classificationRequestId'] = classification_request
        if applicant:
            fields['requestApplicantId'] = applicant
        for key, value in fields.items():
            pieces.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode())
        pieces.append(f'--{boundary}--\r\n'.encode())
        return self.send('/files', 'POST', b''.join(pieces), {'Content-Type': f'multipart/form-data; boundary={boundary}'})


# 仅在条件不成立时中断当前场景，传入的错误说明不得包含凭据和原件。
def check(condition, message):
    if not condition:
        raise AssertionError(message)


# 先检查 HTTP 状态和可选业务码，再将响应体交给下一步断言。
def expect(result, status, code=None):
    actual, body, _ = result
    check(actual == status and (code is None or body.get('code') == code),
          f'预期 {status} {code or ""}，实际 {actual} {body.get("code", "") if isinstance(body, dict) else ""}')
    return body


# 代表申请人提交指定文件动作，产生后续审批所需的申请单。
def request(client, file_path, actions):
    return client.send(file_path + '/access-requests', 'POST', {'permissions': actions, 'reason': '合成验收申请'})


# 用审批账号处理已有申请，额外字段用于覆盖截止时间等条件。
def approve(client, application, **fields):
    return expect(client.send('/access-requests/' + application['id'] + '/decisions', 'POST', {'decision': 'APPROVE', **fields}), 200)


def two_page_pdf():
    """生成两页空白的合成 PDF，不依赖真实文档。"""
    objects = [b'<< /Type /Catalog /Pages 2 0 R >>', b'<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>',
               b'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 72 72] /Resources << >> >>',
               b'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 72 120] /Resources << >> >>']
    document, offsets = bytearray(b'%PDF-1.4\n'), []
    for index, body in enumerate(objects, 1):
        offsets.append(len(document))
        document.extend(f'{index} 0 obj\n'.encode() + body + b'\nendobj\n')
    xref = len(document)
    document.extend(b'xref\n0 5\n0000000000 65535 f \n')
    for offset in offsets:
        document.extend(f'{offset:010d} 00000 n \n'.encode())
    document.extend(f'trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n'.encode())
    return bytes(document)


def archive_fixture(extension):
    """生成可重复使用的最小 Office 包或普通 ZIP，供接口和浏览器共用。"""
    package_ns = 'http://schemas.openxmlformats.org/package/2006'
    office_ns = 'http://schemas.openxmlformats.org'
    relationship_ns = f'{office_ns}/officeDocument/2006/relationships'
    mime_prefix = 'application/vnd.openxmlformats-officedocument'
    documents = {
        'docx': ('word/document.xml', 'wordprocessingml.document',
                 f'<w:document xmlns:w="{office_ns}/wordprocessingml/2006/main">'
                 '<w:body><w:p><w:r><w:t>合成验收文档</w:t></w:r></w:p></w:body></w:document>'),
        'xlsx': ('xl/workbook.xml', 'spreadsheetml.sheet',
                 f'<workbook xmlns="{office_ns}/spreadsheetml/2006/main" xmlns:r="{relationship_ns}">'
                 '<sheets><sheet name="Sample" sheetId="1" r:id="rId1"/></sheets></workbook>'),
        'pptx': ('ppt/presentation.xml', 'presentationml.presentation',
                 f'<p:presentation xmlns:p="{office_ns}/presentationml/2006/main">'
                 '<p:sldSz cx="9144000" cy="6858000"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>'),
    }
    output = io.BytesIO()
    with zipfile.ZipFile(output, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
        if extension == 'zip':
            archive.writestr('sample.txt', '合成验收文件')
        else:
            main_part, content_type, main_xml = documents[extension]
            sheet = ('<Override PartName="/xl/worksheets/sheet1.xml" '
                     f'ContentType="{mime_prefix}.spreadsheetml.worksheet+xml"/>') if extension == 'xlsx' else ''
            archive.writestr('[Content_Types].xml', f'<Types xmlns="{package_ns}/content-types">'
                             f'<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
                             f'<Override PartName="/{main_part}" ContentType="{mime_prefix}.{content_type}.main+xml"/>'
                             f'{sheet}</Types>')
            archive.writestr('_rels/.rels', f'<Relationships xmlns="{package_ns}/relationships">'
                             f'<Relationship Id="rId1" Type="{relationship_ns}/officeDocument" Target="{main_part}"/>'
                             '</Relationships>')
            archive.writestr(main_part, main_xml)
            if extension == 'xlsx':
                archive.writestr('xl/_rels/workbook.xml.rels', f'<Relationships xmlns="{package_ns}/relationships">'
                                 f'<Relationship Id="rId1" Type="{relationship_ns}/worksheet" Target="worksheets/sheet1.xml"/>'
                                 '</Relationships>')
                archive.writestr('xl/worksheets/sheet1.xml', f'<worksheet xmlns="{office_ns}/spreadsheetml/2006/main">'
                                 '<sheetData><row r="1"><c r="A1"><v>1</v></c></row></sheetData></worksheet>')
    return output.getvalue()


# 分别验证附件上传、人员申请和实际交付，区分能下载和能在线预览两种能力。
def verify_attachments(owner, applicant, admin, auditor, candidate, label):
    expected = {
        'docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        'xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        'pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
        'zip': 'application/zip',
    }
    policy = expect(owner.send('/file-capabilities'), 200)
    check(set(policy['attachmentOnlyExtensions']) == expected.keys()
          and expected.keys() <= set(policy['allowedExtensions']), '前端上传能力与附件列表不一致')
    for extension, media_type in expected.items():
        body = archive_fixture(extension)
        name = f'{label}-attachment.{extension}'
        uploaded = expect(owner.upload(name, body, candidate, 'text/plain'), 201)
        check(uploaded['mediaType'] == media_type and not uploaded['previewAvailable'], '附件媒体类型或预览标记不符')
        path = '/files/' + uploaded['id']
        expect(applicant.send(path), 403, 'ACCESS_REQUESTABLE')
        approve(admin, expect(request(applicant, path, ['VIEW']), 201))
        check(not expect(applicant.send(path), 200)['previewAvailable'], '查看权限错误地开启了在线预览')
        expect(applicant.send(path + '/preview'), 415, 'PREVIEW_UNSUPPORTED')
        expect(applicant.send(path + '/download'), 403, 'DOWNLOAD_NOT_GRANTED')
        upgrade = expect(request(applicant, path, ['DOWNLOAD']), 201)
        expect(applicant.send(path + '/download'), 403, 'DOWNLOAD_NOT_GRANTED')
        grant = approve(admin, upgrade)
        result = applicant.send(path + '/download', raw=True)
        check(expect(result, 200) == body, '附件下载与原件字节不一致')
        check(result[2].get_content_type() == 'application/octet-stream'
              and result[2]['Content-Disposition'].startswith('attachment;')
              and name in result[2]['Content-Disposition'], '下载响应未使用附件及文件名')
        expect(owner.send(path + '/acl/' + grant['aclId'], 'DELETE'), 204)
        expect(applicant.send(path + '/download'), 403, 'ACL_REVOKED')
        trail = expect(auditor.send('/audit-events?size=100&q=' + uploaded['id']), 200)['items']
        check(any(item['action'] == 'FILE_DOWNLOAD' and item['outcome'] == 'SUCCESS' for item in trail)
              and any(item['action'] == 'FILE_DOWNLOAD' and item['aclId'] == grant['aclId']
                      and item['reasonCode'] == 'ACL_REVOKED' for item in trail), '附件下载及撤权拒绝的审计未关联')
    normal_docx = archive_fixture('docx')
    for wrong_extension, body in (
        ('docx', archive_fixture('zip')), ('xlsx', normal_docx), ('zip', normal_docx),
        *((extension, normal_docx) for extension in ('doc', 'xls', 'ppt', 'docm', 'xlsm', 'pptm', 'rar', '7z')),
    ):
        expect(owner.upload(f'{label}-wrong.{wrong_extension}', body), 415, 'FILE_TYPE_BLOCKED')
    print('DOCX、XLSX、PPTX、ZIP 的识别、预览拒绝、下载审批、原件字节、撤权审计及格式拒绝均通过')


# 创建独立的合成账号会话，按所选大小限制执行文件、权限和审计验收。
def run(small_limits, expanded_limits):
    credentials = dict(line.strip().split('=', 1) for line in (LOCAL / 'demo.env').read_text().splitlines())
    clients = {key: Client() for key in ('OWNER', 'APPLICANT', 'ADMIN', 'AUDITOR')}
    expect(Client().send('/files'), 401, 'UNAUTHENTICATED')
    same_account = [Client(), Client()]
    # 人工逐张确认图片，再并发提交两次登录，避免多个终端读入混用答案。
    proofs = [client.captcha('OWNER') for client in same_account]
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        list(executor.map(lambda client, proof: client.login('OWNER', credentials['MIYU_DEMO_OWNER'], proof),
                          same_account, proofs))
    for client in same_account:
        expect(client.send('/auth/logout', 'POST'), 204)
    for key, client in clients.items():
        client.login(key, credentials['MIYU_DEMO_' + key])
    owner, applicant, admin, auditor = clients.values()
    candidate = expect(applicant.send('/me'), 200)['id']
    raw = b'miyu synthetic verification\n'
    label = 'miyu-' + uuid.uuid4().hex[:12]
    name = '合成-' + label + '.txt'
    uploaded = expect(owner.upload(name, raw, candidate, 'image/png'), 201)
    check(uploaded['mediaType'] == 'text/plain', '文件媒体类型被浏览器声明覆盖')
    path = '/files/' + uploaded['id']
    # 用完整中文名称和业务编号核对同一上传；服务失败、权限拒绝和成功空页分别断言。
    q = urllib.parse.urlencode({'q': name})
    reopened = expect(owner.send('/files?scope=MINE&' + q), 200)
    check(reopened['total'] == 1 and reopened['items'][0]['id'] == uploaded['id'], '上传后未在本人文件中精确定位')
    expect(owner.send(path), 200)
    check(expect(owner.send(path + '/download', raw=True), 200) == raw, '所有者重开后字节不一致')
    for query in (q, 'q=' + uploaded['id']):
        events = expect(auditor.send('/audit-events?' + query), 200)
        check(any(e['action'] == 'FILE_UPLOAD' and e['targetId'] == uploaded['id'] for e in events['items']),
              '审计名称或编号未命中同一上传')
    missing = expect(auditor.send('/audit-events?' + urllib.parse.urlencode({'q': '无匹配-' + label})), 200)
    check(missing['total'] == 0 and missing['items'] == [], '零结果没有返回成功空页')
    expect(applicant.send('/audit-events?' + q), 403, 'FORBIDDEN')
    check(not expect(applicant.send('/files?q=' + label), 200)['items'], '未授权文件出现在列表')
    expect(auditor.send(path), 404, 'NOT_FOUND')
    expect(applicant.send(path), 403, 'ACCESS_REQUESTABLE')

    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        pending = sorted(executor.map(lambda _: request(applicant, path, ['VIEW']), range(2)), key=lambda result: result[0])
    first = expect(pending[0], 201)
    mine = '/access-requests?scope=MINE&status=PENDING&fileId=' + uploaded['id']
    check([r['id'] for r in expect(applicant.send(mine), 200)['items']] == [first['id']], '未定位本人待审申请')
    check(expect(owner.send(mine), 200)['total'] == 0, '文件所有者读到了他人的申请')
    expect(owner.send('/access-requests/' + first['id']), 404, 'NOT_FOUND')
    expect(applicant.send('/access-requests?scope=REVIEW&fileId=' + uploaded['id']), 403, 'FORBIDDEN')
    expect(admin.send('/access-requests?scope=REVIEW&fileId=' + uploaded['id']), 400, 'INVALID_INPUT')
    check(expect(pending[1], 409, 'REQUEST_PENDING')['details']['accessRequestId'] == first['id'], '并发冲突未定位同一申请')
    expect(request(applicant, path, ['VIEW', 'DOWNLOAD']), 409, 'REQUEST_PENDING')
    view = approve(admin, first)
    days = expect(admin.send('/file-capabilities'), 200)['approvalDefaultDays']
    expiry = datetime.datetime.fromisoformat(view['expiresAt'].replace('Z', '+00:00'))
    decided = datetime.datetime.fromisoformat(view['decidedAt'].replace('Z', '+00:00'))
    duration = expiry - decided
    check(days == 7 and duration == datetime.timedelta(days=days), '能力响应与审批写入的默认期限不同')
    check(expect(applicant.send(path + '/preview', raw=True), 200) == raw, '查看正文不一致')
    expect(applicant.send(path + '/download'), 403, 'DOWNLOAD_NOT_GRANTED')

    upgrade = expect(request(applicant, path, ['DOWNLOAD']), 201)
    expect(applicant.send(path + '/download'), 403, 'DOWNLOAD_NOT_GRANTED')
    download = approve(admin, upgrade)
    check(download['permissions'] == ['DOWNLOAD'], '升级附加了未申请的权限')
    check(expect(applicant.send(path + '/download', raw=True), 200) == raw, '下载正文不一致')
    expect(owner.send(path + '/acl/' + download['aclId'], 'DELETE'), 204)
    expect(applicant.send(path + '/download'), 403, 'ACL_REVOKED')
    expect(applicant.send(path + '/preview', raw=True), 200)
    new_upgrade = expect(request(applicant, path, ['DOWNLOAD']), 201)
    replacement = approve(admin, new_upgrade)
    acl = expect(owner.send(path + '/acl'), 200)
    check(replacement['aclId'] != download['aclId'] and any(
        row['id'] == download['aclId'] and row['status'] == 'REVOKED' for row in acl), '旧授权复活')
    expect(owner.send(path + '/acl/' + view['aclId'], 'DELETE'), 204)
    expect(applicant.send(path + '/download'), 403, 'ACL_REVOKED')
    items = expect(auditor.send('/audit-events?size=100&q=' + path.rsplit('/', 1)[-1]), 200)['items']
    check(any(item['aclId'] == download['aclId'] and item['reasonCode'] == 'ACL_REVOKED' for item in items), '审计未关联撤权拒绝')
    expect(applicant.send('/audit-events'), 403, 'FORBIDDEN')
    print('授权、并发重申保护、下载升级、撤权、审计关联均通过')

    expiry_path = '/files/' + expect(owner.upload(label + '-expiry.txt', raw, candidate), 201)['id']
    expires = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=3)
    approve(admin, expect(request(applicant, expiry_path, ['VIEW', 'DOWNLOAD']), 201), expiresAt=expires.isoformat())
    expect(applicant.send(expiry_path + '/download', raw=True), 200)
    time.sleep(max(0, expires.timestamp() - time.time() + 0.1))
    expect(applicant.send(expiry_path + '/download'), 403, 'ACL_EXPIRED')
    for extension in ('pdf', 'docx', 'xlsx', 'pptx', 'zip'):
        expect(owner.upload(label + '.' + extension, raw, declared='application/pdf'), 415, 'FILE_TYPE_BLOCKED')
    print('实际到期及文本伪报 PDF、Office 或 ZIP 时的格式拒绝均通过')

    pdf = two_page_pdf()
    pdf_path = '/files/' + expect(owner.upload(label + '-preview.pdf', pdf, candidate, 'application/octet-stream'), 201)['id']
    approve(admin, expect(request(applicant, pdf_path, ['VIEW']), 201))
    page_two = applicant.send(pdf_path + '/preview?page=2', raw=True)
    check(expect(page_two, 200).startswith(b'\x89PNG\r\n\x1a\n') and page_two[2].get('X-Preview-Page') == '2'
          and page_two[2].get('X-Preview-Pages') == '2', 'PDF 第 2 页没有返回正确的 PNG 和页数')
    expect(applicant.send(pdf_path + '/download'), 403, 'DOWNLOAD_NOT_GRANTED')
    check(expect(owner.send(pdf_path + '/download', raw=True), 200) == pdf, 'PDF 下载未返回原文')
    print('PDF 查看权支持逐页 PNG 预览，原始 PDF 下载继续校验权限')

    # 低配额模式保留独立用量，附件闭环在默认配额下运行。
    if not small_limits and not expanded_limits:
        verify_attachments(owner, applicant, admin, auditor, candidate, label)

    if small_limits:
        policy = expect(owner.send('/file-capabilities'), 200)
        check(policy['maxUploadBytes'] == 4096 and policy['quotaBytes'] == 7000, '小字节测试配置未生效')
        expect(owner.upload(label + '-oversize.txt', b'x' * 4100), 413, 'FILE_TOO_LARGE')
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
            quota = sorted(executor.map(lambda n: owner.upload(f'{label}-quota{n}.txt', b'x' * 3501), range(2)),
                           key=lambda result: result[0])
        expect(quota[0], 201)
        expect(quota[1], 422, 'QUOTA_EXCEEDED')
        print('Servlet 单件上限 4096 字节、账号配额 7000 字节和并发超配拒绝均通过')
    if expanded_limits:
        policy = expect(owner.send('/file-capabilities'), 200)
        check(policy['maxUploadBytes'] == 8192 and policy['quotaBytes'] == 19000, '扩大后的配置未生效')
        expect(owner.upload(label + '-expanded-size.txt', b'x' * 4100), 201)
        for n in range(2):
            expect(owner.upload(f'{label}-expanded-quota{n}.txt', b'x' * 3501), 201)
        print('单件和账号配额调整后，原拒绝样本经实际请求成功上传')

    old = applicant.token
    refreshed = expect(applicant.send('/auth/refresh', 'POST'), 200)
    check(refreshed['accessToken'], '刷新没有返回 JWT')
    applicant.token = refreshed['accessToken']
    expect(applicant.send('/auth/logout', 'POST'), 204)
    expect(applicant.send('/me'), 401, 'UNAUTHENTICATED')
    applicant.token = old
    expect(applicant.send('/me'), 401, 'UNAUTHENTICATED')
    print('受信 HTTPS、会话续期与退出失效均通过')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--small-limits', action='store_true')
    modes.add_argument('--expanded-limits', action='store_true')
    settings = parser.parse_args()
    run(settings.small_limits, settings.expanded_limits)
