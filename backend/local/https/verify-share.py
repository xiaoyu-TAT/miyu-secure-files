#!/usr/bin/env python3
"""用项目 CA 和本地合成账号验证受邀分享；输出只使用结果与状态码。"""

import concurrent.futures
import datetime
import json
import sys
import time
import urllib.parse
import uuid

sys.dont_write_bytecode = True
from verify import Client, LOCAL, ORIGIN, approve, archive_fixture, check, expect, request


# 按指定接收人、期限和动作创建一份临时邀请，供后续领取和撤销用例复用。
def share_fixture(owner, row, recipients, *, permission='PREVIEW', seconds=3600, password=None, limit=None):
    expiry = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(seconds=seconds)
    fields = {'fileId': row['id'], 'expectedCurrentVersionId': row['currentVersionId'],
              'operationId': str(uuid.uuid4()), 'audience': 'INVITED', 'inviteeIds': recipients, 'permission': permission,
              'expiresAt': expiry.isoformat(), 'watermark': True}
    if password:
        fields['password'] = password
    if limit:
        fields['maxAccessCount'] = limit
    created = expect(owner.send('/shares', 'POST', fields), 201)
    url = urllib.parse.urlsplit(created['url'])
    check(url.path == '/s' and url.scheme + '://' + url.netloc == ORIGIN and bool(url.fragment),
          '分享入口应是本机 HTTPS，浏览器导航把令牌保存在片段')
    return created, '/public/shares/' + url.fragment


# 以当前收件人身份领取短期访问凭证，按场景决定是否提交口令。
def redeem(client, path, password=None):
    payload = {'password': password} if password else {}
    return client.send(path + '/sessions', 'POST', payload)


# 以领取到的凭证请求预览或下载，保留拒绝响应供调用者核对。
def content(client, path, ticket, mode, raw=False):
    return client.send(path + '/' + mode, headers={'X-Share-Ticket': ticket}, raw=raw)


# 比较分享创建人、受邀人和其他账号的访问结果，核对次数、期限与撤销对交付的影响。
def run():
    passwords = dict(line.strip().split('=', 1) for line in (LOCAL / 'demo.env').read_text().splitlines())
    clients = {role: Client() for role in ('OWNER', 'APPLICANT', 'ADMIN', 'AUDITOR')}
    for role, client in clients.items():
        client.login(role, passwords['MIYU_DEMO_' + role])
    owner, invitee, other, auditor = clients.values()
    invitee_id = expect(invitee.send('/me'), 200)['id']
    other_id = expect(other.send('/me'), 200)['id']
    label = 'share-' + uuid.uuid4().hex[:12]
    body = '密屿受邀分享合成文档'.encode()
    row = expect(owner.upload(label + '.txt', body, invitee_id, security_level='INTERNAL'), 201)
    direct_path = '/files/' + row['id']
    fixture_password = '合成验收' * 8
    before, preview = share_fixture(owner, row, [invitee_id, other_id], password=fixture_password, limit=2)
    manage_preview = '/shares/' + before['id']
    expect(Client().send(preview), 401, 'UNAUTHENTICATED')
    expect(auditor.send(preview), 403, 'SHARE_AUDIENCE_DENIED')
    expect(redeem(auditor, preview), 403, 'SHARE_AUDIENCE_DENIED')
    expect(redeem(invitee, preview, 'ordinary-wrong'), 403, 'SHARE_PASSWORD_INVALID')
    check(expect(owner.send(manage_preview), 200)['usedAccessCount'] == 0, '失败的兑换消耗了额度')
    check(expect(invitee.send(preview), 200)['passwordRequired'], '入口未声明口令')
    first = expect(redeem(invitee, preview, fixture_password), 201)['accessTicket']
    second = expect(redeem(other, preview, fixture_password), 201)['accessTicket']
    check(expect(redeem(invitee, preview, fixture_password), 410, 'SHARE_UNAVAILABLE')['details']['status'] == 'EXHAUSTED',
          '耗尽后仍能兑换新会话')
    png = content(invitee, preview, first, 'preview', True)
    check(expect(png, 200).startswith(b'\x89PNG\r\n\x1a\n') and png[2].get_content_type() == 'image/png',
          '仅预览分享应交付生成的 PNG')
    expect(content(invitee, preview, first, 'download'), 403, 'DOWNLOAD_NOT_GRANTED')
    expect(invitee.send(direct_path + '/download'), 403, 'ACCESS_REQUESTABLE')
    listed = expect(owner.send('/shares?status=EXHAUSTED'), 200)['items']
    item = next(entry for entry in listed if entry['id'] == before['id'])
    check('url' not in item and 'passwordHash' not in item and item['usedAccessCount'] == 2, '管理列表字段异常')

    # 两条分享及一条直接授权互相独立。直接授权走正式申请和管理员批准。
    direct = approve(other, expect(request(invitee, direct_path, ['VIEW', 'DOWNLOAD']), 201))
    downloadable, download_path = share_fixture(owner, row, [invitee_id], permission='DOWNLOAD',
                                                limit=1, password=fixture_password)
    # 唯一一次领取仍可用于多次读取。错误口令、预览和下载均不应改变领取计数。
    expect(redeem(invitee, download_path, 'ordinary-wrong'), 403, 'SHARE_PASSWORD_INVALID')
    manage_download = '/shares/' + downloadable['id']
    check(expect(owner.send(manage_download), 200)['usedAccessCount'] == 0, '错误口令消耗了一次领取额度')
    allowed = expect(redeem(invitee, download_path, fixture_password), 201)['accessTicket']
    check(expect(owner.send(manage_download), 200)['usedAccessCount'] == 1, '成功领取后次数未更新')
    expect(content(invitee, download_path, allowed, 'preview', True), 200)
    expect(redeem(invitee, download_path, fixture_password), 410, 'SHARE_UNAVAILABLE')
    expect(owner.send(manage_preview + '/invitees/' + invitee_id, 'DELETE'), 204)
    expect(owner.send(manage_preview + '/invitees/' + invitee_id, 'DELETE'), 204)
    expect(content(invitee, preview, first, 'preview'), 403, 'SHARE_INVITATION_REVOKED')
    expect(redeem(invitee, preview), 403, 'SHARE_INVITATION_REVOKED')
    expect(content(other, preview, second, 'preview', True), 200)
    check(expect(invitee.send(direct_path + '/download', raw=True), 200) == body, '撤单人误删直接 ACL')

    expect(owner.send(manage_preview, 'DELETE'), 204)
    expect(owner.send(manage_preview, 'DELETE'), 204)
    expect(content(other, preview, second, 'preview'), 410, 'SHARE_UNAVAILABLE')
    check(expect(invitee.send(direct_path + '/download', raw=True), 200) == body, '撤整条误删直接 ACL')
    expect(owner.send(direct_path + '/acl/' + direct['aclId'], 'DELETE'), 204)
    expect(invitee.send(direct_path + '/download'), 403, 'ACL_REVOKED')
    result = content(invitee, download_path, allowed, 'download', True)
    check(expect(result, 200) == body and result[2]['Content-Disposition'].startswith('attachment;'), '分享未交付附件原件')
    check(expect(owner.send(manage_download), 200)['usedAccessCount'] == 1, '预览或下载额外占用了领取次数')
    expect(owner.send(manage_download, 'DELETE'), 204)
    expect(content(invitee, download_path, allowed, 'download'), 410, 'SHARE_UNAVAILABLE')

    expiring, expiry_path = share_fixture(owner, row, [invitee_id], seconds=3)
    brief = expect(redeem(invitee, expiry_path), 201)['accessTicket']
    expect(content(invitee, expiry_path, brief, 'preview', True), 200)
    expiry = datetime.datetime.fromisoformat(expiring['expiresAt']).timestamp()
    time.sleep(max(0, expiry - time.time() + 0.15))
    check(expect(content(invitee, expiry_path, brief, 'preview'), 410, 'SHARE_UNAVAILABLE')['details']['status'] == 'EXPIRED',
          '旧凭证未按分享截止时间失效')

    # 两个已受邀账号同时兑换一次额度，交易内只能签发一张凭证。
    one, one_path = share_fixture(owner, row, [invitee_id, other_id], limit=1)
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        racing = list(executor.map(lambda client: redeem(client, one_path), (invitee, other)))
    check(sorted(result[0] for result in racing) == [201, 410], '并发兑换突破次数限制')
    check(expect(owner.send('/shares/' + one['id']), 200)['usedAccessCount'] == 1, '并发兑换计数不正确')

    share_input = {'fileId': row['id'], 'expectedCurrentVersionId': row['currentVersionId'],
                   'operationId': str(uuid.uuid4()), 'audience': 'INVITED', 'inviteeIds': [invitee_id], 'permission': 'PREVIEW',
                   'expiresAt': (datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(hours=1)).isoformat()}
    for audience in ('ORGANIZATION', 'LINK'):
        expect(owner.send('/shares', 'POST', {**share_input, 'audience': audience}), 422, 'POLICY_BLOCKED')
    restricted = expect(owner.upload(label + '-restricted.txt', body, security_level='RESTRICTED'), 201)
    expect(owner.send('/shares', 'POST', {**share_input, 'fileId': restricted['id'],
        'expectedCurrentVersionId': restricted['currentVersionId'], 'operationId': str(uuid.uuid4())}), 422, 'POLICY_BLOCKED')
    for extension in ('docx', 'zip'):
        archive = archive_fixture(extension)
        attachment = expect(owner.upload(label + '.' + extension, archive, security_level='INTERNAL'), 201)
        expect(owner.send('/shares', 'POST', {**share_input, 'fileId': attachment['id'],
        'expectedCurrentVersionId': attachment['currentVersionId'], 'operationId': str(uuid.uuid4())}), 415, 'PREVIEW_UNSUPPORTED')
        _, attachment_path = share_fixture(owner, attachment, [invitee_id], permission='DOWNLOAD')
        ticket = expect(redeem(invitee, attachment_path), 201)['accessTicket']
        expect(content(invitee, attachment_path, ticket, 'preview'), 415, 'PREVIEW_UNSUPPORTED')
        check(expect(content(invitee, attachment_path, ticket, 'download', True), 200) == archive, '附件下载字节不一致')

    trail = expect(auditor.send('/audit-events?size=100&q=' + before['id']), 200)['items']
    recorded = json.dumps(trail, ensure_ascii=False)
    check(not any(value in recorded for value in (before['url'], preview.rsplit('/', 1)[-1], first, second, fixture_password)),
          '审计响应包含分享凭证或口令')
    expected_audit = {('SHARE_CREATED', 'SUCCESS'), ('SHARE_REDEEM', 'DENIED'), ('SHARE_REDEEM', 'SUCCESS'),
                      ('SHARE_PREVIEW', 'SUCCESS'), ('SHARE_DOWNLOAD', 'DENIED'),
                      ('SHARE_INVITATION_REVOKED', 'SUCCESS'), ('SHARE_REVOKED', 'SUCCESS')}
    check(expected_audit <= {(event['action'], event['outcome']) for event in trail}
          and all(event['shareId'] == before['id'] for event in trail), '审计未按分享编号关联')
    check(sum(event['action'] == 'SHARE_REVOKED' and event['outcome'] == 'SUCCESS' for event in trail) == 1,
          '重复撤销产生重复审计')
    check(sum(event['action'] == 'SHARE_INVITATION_REVOKED' and event['outcome'] == 'SUCCESS' for event in trail) == 1,
          '重复撤邀请产生重复审计')
    downloads = expect(auditor.send('/audit-events?q=' + downloadable['id']), 200)['items']
    check(any(event['action'] == 'SHARE_DOWNLOAD' and event['outcome'] == 'SUCCESS' for event in downloads), '缺少下载审计')
    expect(invitee.send('/audit-events?q=' + before['id']), 403, 'FORBIDDEN')
    for client in clients.values():
        expect(client.send('/auth/logout', 'POST'), 204)
    print('受邀分享 HTTPS 通过：登录、口令、并发限次、受邀与密级限制、预览与下载、到期、两种撤销、独立 ACL、附件和审计。')


if __name__ == '__main__':
    run()
