#!/usr/bin/env python3
"""在受信本机 HTTPS 验收实际 Core ML 推理，只用服务器内置的合成 TXT。"""

import argparse
import datetime
import sys
import time
import uuid

sys.dont_write_bytecode = True
from verify import Client, LOCAL, check, expect


SUGGESTIONS = '/file-classification-suggestions'
VERSION = 'miyu-zh-v1'
FIXTURES = {'PUBLIC_NOTICE': 'PUBLIC', 'INTERNAL_GUIDE': 'INTERNAL',
            'CONFIDENTIAL_RECORD': 'CONFIDENTIAL', 'RESTRICTED_POLICY': 'RESTRICTED'}


# 用已登记的样例编号请求本机推理，复核模型版本与建议可用状态。
def suggest(client, fixture, status='AVAILABLE'):
    result = client.send(SUGGESTIONS, 'POST', {'fixtureId': fixture}, timeout=12)
    advice = expect(result, 200)
    check(advice['source'] == 'LOCAL_MODEL' and advice['modelVersion'] == VERSION
          and advice['status'] == status and advice['requestId'] == result[2]['X-Request-Id'],
          '本机推理来源、版本或状态有误')
    check(advice['suggestedSecurityLevel'] == (FIXTURES[fixture] if status == 'AVAILABLE' else None),
          '实际模型密级与合成样例预期不符')
    check(advice['expiresAt'], '本机建议必须提供截止时间')
    return advice


# 将样例载入、模型建议和文件上传串起来，检查建议能否与实际样例正确对应。
def run(mode):
    credentials = dict(line.strip().split('=', 1) for line in (LOCAL / 'demo.env').read_text().splitlines())
    clients = {role: Client() for role in ('OWNER', 'APPLICANT', 'AUDITOR')}
    for role, client in clients.items():
        client.login(role, credentials['MIYU_DEMO_' + role])
    owner, employee, auditor = clients.values()
    name = 'local-classifier-' + uuid.uuid4().hex[:10]
    path = '/file-classification-fixtures/PUBLIC_NOTICE'
    check(expect(owner.send('/file-capabilities'), 200)['localClassificationEnabled'], '启动时未显式启用本机模型')
    expect(Client().send(path), 401, 'UNAUTHENTICATED')
    expect(auditor.send(path), 403, 'FORBIDDEN')
    expect(auditor.send(SUGGESTIONS, 'POST', {'fixtureId': 'PUBLIC_NOTICE'}), 403, 'FORBIDDEN')
    expect(owner.send(SUGGESTIONS, 'POST', {'fixtureId': 'UNKNOWN'}), 400, 'INVALID_INPUT')
    expect(owner.send(SUGGESTIONS, 'POST', {'fixtureId': 'PUBLIC_NOTICE', 'text': '合成普通正文'}),
           400, 'INVALID_INPUT')

    public_sample = expect(owner.send(path), 200)
    public_body = public_sample['text'].encode()
    if mode == 'expiry':
        receipt = suggest(owner, 'PUBLIC_NOTICE')
        deadline = datetime.datetime.fromisoformat(receipt['expiresAt']).timestamp()
        time.sleep(max(0, deadline - time.time() + 0.2))
        expect(owner.upload(name + '-expired.txt', public_body, security_level='PUBLIC',
                            classification_request=receipt['requestId']), 422, 'CLASSIFICATION_REFERENCE_INVALID')
        expect(owner.upload(name + '-expired.txt', public_body, security_level='PUBLIC'), 201)
        print('HTTPS 已复验真实截止时间后的旧建议拒绝和手动上传。')
    elif mode in ('unavailable', 'timeout'):
        started = time.monotonic()
        unavailable = suggest(owner, 'PUBLIC_NOTICE', 'UNAVAILABLE')
        elapsed = time.monotonic() - started
        if mode == 'timeout':
            check(7.5 <= elapsed < 12, '本机子进程未在配置的时限终止')
        fallback = expect(owner.upload(name + '-manual.txt', public_body, security_level='INTERNAL',
                                       classification_request=unavailable['requestId']), 201)
        check(fallback['securityLevel'] == 'INTERNAL', '模型不可用时未保留手动上传')
        print('本机模型超时，手动上传通过。' if mode == 'timeout'
              else '模型文件暂不可用时返回 LOCAL_MODEL / UNAVAILABLE，手动上传通过。')
    else:
        suggestions = {fixture: suggest(owner, fixture) for fixture in FIXTURES}
        receipt = suggestions['PUBLIC_NOTICE']['requestId']
        expect(owner.upload(name + '-mismatch.txt', '另一份合成 TXT'.encode(), security_level='PUBLIC',
                            classification_request=receipt), 422, 'CLASSIFICATION_REFERENCE_INVALID')
        expect(owner.upload(name + '-manual-confirm.txt', public_body, security_level=None, classification_request=receipt),
               400, 'INVALID_INPUT')
        uploaded = expect(owner.upload(name + '-override.txt', public_body, security_level='RESTRICTED',
                                       classification_request=receipt), 201)
        check(uploaded['securityLevel'] == 'RESTRICTED', '实际入库没有采用人工确认的密级')
        recipient = expect(employee.send('/me'), 200)['id']
        expiry = datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(hours=1)
        expect(owner.send('/shares', 'POST', {'fileId': uploaded['id'], 'audience': 'INVITED',
        'expectedCurrentVersionId': uploaded['currentVersionId'], 'operationId': str(uuid.uuid4()), 'inviteeIds': [recipient],
                                             'permission': 'DOWNLOAD', 'expiresAt': expiry.isoformat()}), 422, 'POLICY_BLOCKED')
        audit = expect(auditor.send('/audit-events?q=' + receipt), 200)['items']
        observed = next(event for event in audit if event['action'] == 'CLASSIFICATION_SUGGESTION')
        confirmed = next(event for event in audit if event['action'] == 'FILE_UPLOAD')
        check(observed['reasonCode'] == 'CLASSIFICATION_LOCAL_READY' and observed['targetId'] is None
              and observed['targetName'] is None and confirmed['confirmedSecurityLevel'] == 'RESTRICTED',
              '本机模型审计与最终确认未正确关联')
        check('text' not in observed and 'classificationFixture' not in observed, '建议审计暴露了样例资料')
        mock = expect(owner.send(SUGGESTIONS, 'POST', {'sample': 'PUBLIC_NOTICE'}), 200)
        check(mock['source'] == 'LOCAL_MOCK' and mock['modelVersion'] is None, '固定模拟与真实模型来源未区分')
        print('HTTPS 已实测四种真实模型分类、非样例拒绝关联、人工覆盖、分享策略和脱敏审计。')
    for client in clients.values():
        expect(client.send('/auth/logout', 'POST'), 204)


if __name__ == '__main__':
    modes = argparse.ArgumentParser()
    modes.add_argument('mode', nargs='?', default='inference', choices=('inference', 'expiry', 'unavailable', 'timeout'))
    run(modes.parse_args().mode)
