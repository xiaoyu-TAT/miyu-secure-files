#!/usr/bin/env python3
"""以合成样例验收本机模拟建议与真正的上传。认证凭证与文件正文不输出。"""

import datetime
import json
import sys
import uuid

sys.dont_write_bytecode = True
from verify import Client, LOCAL, check, expect


SUGGESTIONS = '/file-classification-suggestions'


# 对照样例检查模拟建议、预期密级以及响应头中的追踪号，返回供后续上传引用的建议。
def suggest(client, sample, expected_status, expected_level):
    result = client.send(SUGGESTIONS, 'POST', {'sample': sample})
    suggestion = expect(result, 200)
    check(suggestion['source'] == 'LOCAL_MOCK' and suggestion['status'] == expected_status
          and suggestion['suggestedSecurityLevel'] == expected_level,
          '模拟建议状态或密级不符')
    check(result[2]['X-Request-Id'] == suggestion['requestId'], '建议响应须携带服务端追踪号')
    return suggestion


# 分别以未登录、无权限和允许上传的身份核对建议入口，再验证建议与上传的关联。
def run():
    passwords = dict(line.strip().split('=', 1) for line in (LOCAL / 'demo.env').read_text().splitlines())
    clients = {role: Client() for role in ('OWNER', 'APPLICANT', 'AUDITOR')}
    for role, client in clients.items():
        client.login(role, passwords['MIYU_DEMO_' + role])
    owner, recipient, auditor = clients.values()
    sample_only = {'sample': 'CONFIDENTIAL_RECORD'}
    expect(Client().send(SUGGESTIONS, 'POST', sample_only), 401, 'UNAUTHENTICATED')
    expect(auditor.send(SUGGESTIONS, 'POST', sample_only), 403, 'FORBIDDEN')
    expect(owner.send(SUGGESTIONS, 'POST', {'sample': 'UNKNOWN'}), 400, 'INVALID_INPUT')
    expect(owner.send(SUGGESTIONS, 'POST', {**sample_only, 'note': 'synthetic-extra'}), 400, 'INVALID_INPUT')
    check(expect(owner.send('/file-capabilities'), 200)['classificationDemoAvailable'], '本机演示能力未开放')

    name = 'miyu-classification-' + uuid.uuid4().hex[:9]
    body = '合成正文：仅用于本机上传验收'.encode()
    adopted = suggest(owner, 'CONFIDENTIAL_RECORD', 'AVAILABLE', 'CONFIDENTIAL')
    adopt_id = adopted['requestId']
    check(not expect(owner.send('/files?q=' + name), 200)['items'], '请求建议时写入了文件')
    expect(owner.upload(name + '-adopt.txt', body, security_level=None, classification_request=adopt_id), 400, 'INVALID_INPUT')
    expect(owner.upload(name + '-adopt.txt', body, security_level='UNKNOWN', classification_request=adopt_id), 400, 'INVALID_INPUT')
    expect(owner.upload(name + '-invalid.pdf', body, security_level='CONFIDENTIAL', classification_request=adopt_id),
           415, 'FILE_TYPE_BLOCKED')
    expect(auditor.upload(name + '-role.txt', body, classification_request=adopt_id), 403, 'FORBIDDEN')
    stored = expect(owner.upload(name + '-adopt.txt', body, security_level='CONFIDENTIAL',
                                 classification_request=adopt_id), 201)
    check(stored['securityLevel'] == 'CONFIDENTIAL', '采用后未按显式提交的机密级入库')
    expect(owner.upload(name + '-stale.txt', body, security_level='CONFIDENTIAL', classification_request=adopt_id),
           422, 'CLASSIFICATION_REFERENCE_INVALID')
    expect(recipient.send('/files/' + stored['id']), 404, 'NOT_FOUND')

    different = suggest(owner, 'PUBLIC_NOTICE', 'AVAILABLE', 'PUBLIC')
    override_id = different['requestId']
    restricted = expect(owner.upload(name + '-override.txt', body, security_level='RESTRICTED',
                                     classification_request=override_id), 201)
    check(restricted['securityLevel'] == 'RESTRICTED', '模拟建议替代了人工提交的密级')
    invitee_id = expect(recipient.send('/me'), 200)['id']
    expiry = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(hours=1)
    expect(owner.send('/shares', 'POST', {'fileId': restricted['id'], 'audience': 'INVITED',
        'expectedCurrentVersionId': restricted['currentVersionId'], 'operationId': str(uuid.uuid4()), 'inviteeIds': [invitee_id],
                                         'permission': 'DOWNLOAD', 'expiresAt': expiry.isoformat()}), 422, 'POLICY_BLOCKED')

    unavailable = suggest(owner, 'UNAVAILABLE', 'UNAVAILABLE', None)
    fallback = expect(owner.upload(name + '-fallback.txt', body, security_level='INTERNAL',
                                   classification_request=unavailable['requestId']), 201)
    manual = expect(owner.upload(name + '-manual.txt', body, security_level='PUBLIC'), 201)
    check(fallback['securityLevel'] == 'INTERNAL' and manual['securityLevel'] == 'PUBLIC', '手动分级上传结果不符')

    for file, status, level, suggestion in (
        (stored, 'AVAILABLE', 'CONFIDENTIAL', adopted),
        (restricted, 'AVAILABLE', 'RESTRICTED', different),
        (fallback, 'UNAVAILABLE', 'INTERNAL', unavailable),
        (manual, 'NOT_REQUESTED', 'PUBLIC', None),
    ):
        number = suggestion['requestId'] if suggestion else file['id']
        events = expect(auditor.send('/audit-events?q=' + number), 200)['items']
        uploads = [event for event in events if event['action'] == 'FILE_UPLOAD']
        check(len(uploads) == 1 and uploads[0]['targetId'] == file['id'] and uploads[0]['classificationStatus'] == status
              and uploads[0]['confirmedSecurityLevel'] == level
              and uploads[0]['classificationRequestId'] == (number if suggestion else None), '上传审计字段不符')
        if suggestion:
            original = next(event for event in events if event['action'] == 'CLASSIFICATION_SUGGESTION')
            check(original['classificationStatus'] == status and original['targetId'] is None
                  and original['targetName'] is None and original['confirmedSecurityLevel'] is None, '建议事件携带了额外文件信息')
            check(suggestion['reason'] not in json.dumps(events, ensure_ascii=False), '审计写入了建议说明')
        check(body.decode() not in json.dumps(events, ensure_ascii=False), '审计写入了文件正文')

    expect(owner.send('/audit-events?q=' + adopt_id), 403, 'FORBIDDEN')
    for client in clients.values():
        expect(client.send('/auth/logout', 'POST'), 204)
    print('分级模拟 HTTPS 通过：人工采用、覆盖、不可用后手动分级、权限与文件策略、审计关联。')


if __name__ == '__main__':
    run()
