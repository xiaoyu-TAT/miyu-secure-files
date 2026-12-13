#!/usr/bin/env python3
"""用合成文件在受信 HTTPS 验证日常团队知识库或原报销小样的资料与权限。"""

import json
import sys
import uuid

sys.dont_write_bytecode = True
from verify import Client, LOCAL, approve, check, expect, request


SCOPE = 'reimbursement-demo'
QUESTION = '报销需要哪些材料？'
PATH = f'/knowledge-bases/{SCOPE}/questions'
MATERIALS = ['合成申请单', '合成收据', '项目编号 ZX-42']


# 以给定账号发送合成问题，保留接口响应供调用者区分拒绝与无依据。
def ask(client, question=QUESTION):
    return client.send(PATH, 'POST', {'question': question})


# 资料不足时检查回答和引用均已清空，不能残留上一次的内容。
def none(result):
    body = expect(result, 200)
    check(body['status'] == 'INSUFFICIENT_EVIDENCE' and not body['answer'] and not body['citations'],
          '无可用依据时答复或引用未清除')
    return body


# 按实例中已有的资料范围选择校验场景，对照不同身份实际能看到的回答和出处。
def run():
    credentials = dict(line.strip().split('=', 1) for line in (LOCAL / 'demo.env').read_text().splitlines())
    clients = {role: Client() for role in ('OWNER', 'APPLICANT', 'ADMIN', 'AUDITOR')}
    for role, client in clients.items():
        client.login(role, credentials['MIYU_DEMO_' + role])
    owner, applicant, admin, auditor = clients.values()
    # 日常团队资料读取本人目录中的示例；受限账号、文件版本和原件仍走真实 HTTPS 接口。
    if any(scope['id'] == 'campus-team' for scope in expect(owner.send('/knowledge-bases'), 200)):
        base = '/knowledge-bases/campus-team'
        try:
            for member in (owner, applicant):
                catalogue = expect(member.send(base + '/topics'), 200)
                check(bool(catalogue), '当前演示成员未见可查资料')
                source = catalogue[0]
                result = expect(member.send(base + '/questions', 'POST', {'question': source['question']}), 200)
                check(result['status'] == 'ANSWERED' and len(result['citations']) == 1, '示例问题未命中')
                reference = result['citations'][0]
                check(reference['fileId'] == source['fileId'] and reference['versionId'] == source['versionId'],
                      '答复引用与登记原件不一致')
                check(expect(member.send('/files/' + source['fileId']), 200)['currentVersionId'] == source['versionId'],
                      '引用文件已换版')
            expect(auditor.send(base + '/topics'), 404)
            print('日常团队知识库 HTTPS 通过：成员目录、示例问答、原件版本和审计账号拒绝。')
        finally:
            for client in clients.values():
                expect(client.send('/auth/logout', 'POST'), 204)
        return
    for member in (owner, applicant):
        scopes = expect(member.send('/knowledge-bases'), 200)
        demo_scope = [scope for scope in scopes if scope['id'] == SCOPE]
        check(len(demo_scope) == 1 and demo_scope[0]['mode'] == 'EXTRACTIVE', '独立的合成报销范围错误')
    expect(Client().send('/knowledge-bases'), 401, 'UNAUTHENTICATED')
    check(expect(auditor.send('/knowledge-bases'), 200) == [], '非成员收到范围清单')
    expect(ask(auditor), 404, 'NOT_FOUND')
    expect(owner.send('/knowledge-bases/another-scope/questions', 'POST', {'question': QUESTION}), 404, 'NOT_FOUND')

    authorized = expect(ask(owner), 200)
    check(authorized['status'] == 'ANSWERED' and authorized['mode'] == 'EXTRACTIVE' and authorized['answer'] == MATERIALS,
          '上传员工没有拿到预期合成材料')
    citation = authorized['citations'][0]
    check(len(authorized['citations']) == 1 and citation['title'] == '合成报销材料清单.txt', '引用未关联登记资料')
    path = '/files/' + citation['fileId']
    check(expect(owner.send(path), 200)['currentVersionId'] == citation['versionId'], '引用版本不符')

    before = none(ask(applicant))
    timing = expect(ask(applicant, '报销受理时间是什么时候？'), 200)
    check(timing['status'] == 'ANSWERED' and timing['answer'] == ['每周二上午受理', '节假日顺延至下一工作日'],
          '同一成员的另一份可读资料无法按问题检索')
    none(ask(owner, '实验室场地怎样申请？'))
    outside_fact = '合成范围之外的表单'
    label = 'rag-outside-' + uuid.uuid4().hex[:8]
    expect(owner.upload(label + '.txt', ('# 报销材料清单\n- ' + outside_fact + '\n').encode()), 201)
    after_upload = expect(ask(owner), 200)
    check(after_upload['answer'] == MATERIALS and outside_fact not in json.dumps(after_upload, ensure_ascii=False),
          '普通上传进入了已限定的知识库')

    # 独立分享可查看同一文件，但不会给问答增加任何直接 VIEW 权限。
    from datetime import datetime, timedelta, timezone
    recipient = expect(applicant.send('/me'), 200)['id']
    expires = (datetime.now(timezone.utc) + timedelta(minutes=10)).isoformat()
    share = expect(owner.send('/shares', 'POST', {'fileId': citation['fileId'], 'audience': 'INVITED',
                'inviteeIds': [recipient], 'permission': 'PREVIEW', 'expiresAt': expires}), 201)
    try:
        link = share['url'].split('#', 1)[1]
        expect(applicant.send('/public/shares/' + link + '/sessions', 'POST', {}), 201)
        none(ask(applicant))
    finally:
        expect(owner.send('/shares/' + share['id'], 'DELETE'), 204)

    direct = approve(admin, expect(request(applicant, path, ['VIEW']), 201))
    try:
        allowed = expect(ask(applicant), 200)
        check(allowed['answer'] == MATERIALS and allowed['citations'] == [citation], '直接查看授权后未刷新可用范围')
        expect(applicant.send(path), 200)
    finally:
        expect(owner.send(path + '/acl/' + direct['aclId'], 'DELETE'), 204)
    revoked = none(ask(applicant))
    expect(applicant.send(path), 403, 'ACL_REVOKED')

    for reply, expected_code in ((authorized, 'KNOWLEDGE_ANSWERED'), (before, 'KNOWLEDGE_NO_EVIDENCE'),
                                 (revoked, 'KNOWLEDGE_NO_EVIDENCE')):
        audit = expect(auditor.send('/audit-events?q=' + reply['requestId']), 200)['items']
        event = next(entry for entry in audit if entry['action'] == 'KNOWLEDGE_QUESTION')
        check(event['reasonCode'] == expected_code and event['knowledgeScope'] == SCOPE
              and event['targetId'] is None, '知识库审计状态不符')
        expected_sources = [{'fileId': citation['fileId'], 'versionId': citation['versionId']}] if reply is authorized else []
        check(event['knowledgeSources'] == expected_sources, '审计保存了未获准的来源或缺少实际来源')
        serialized = json.dumps(event, ensure_ascii=False)
        check(QUESTION not in serialized and all(fact not in serialized for fact in MATERIALS),
              '审计包含问题或答复')
    expect(applicant.send('/audit-events?q=' + revoked['requestId']), 403, 'FORBIDDEN')
    expect(applicant.send('/auth/logout', 'POST'), 204)
    expect(ask(applicant), 401, 'UNAUTHENTICATED')
    for user in (owner, admin, auditor):
        expect(user.send('/auth/logout', 'POST'), 204)
    print('本机知识库 HTTPS 通过：范围、同题按权、分享隔离、授权撤销、旧引用、依据不足和脱敏审计。')


if __name__ == '__main__':
    run()
