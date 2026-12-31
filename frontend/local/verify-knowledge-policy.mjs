/** 使用合成会话检查浏览器中的角色配置、菜单和授权目录；两种身份共用一份内存策略。 */
import assert from 'node:assert/strict'

/** 在传入的隔离上下文中分别打开管理员和成员页。用内存策略检查菜单、功能授权与成员范围变化是否分别生效。 */
export async function verifyKnowledgePolicy(context, origin) {
  const manager = await context.newPage()
  const member = await context.newPage()
  const unexpected = []
  const writes = []
  let hasScope = true
  let currentMember = 'js'
  let topicsAvailable = true
  let questionCount = 0
  const scopeId = 'hutb-public'
  const permissions = [
    ['USE_KNOWLEDGE', '使用知识库'], ['MANAGE_KNOWLEDGE', '管理知识库'],
    ['MANAGE_FILES', '文件与分享'], ['UPLOAD_FILES', '上传文件'], ['MANAGE_ROLES', '管理角色配置'],
  ].map(([code, name]) => ({ code, name }))
  const menus = [
    { code: 'CAMPUS_KNOWLEDGE', name: '湖南工商大学知识库', permission: 'USE_KNOWLEDGE' },
    { code: 'ROLE_SETTINGS', name: '角色与权限', permission: 'MANAGE_ROLES' },
  ]
  const platform = { code: 'SUPER_ADMIN', name: '校园平台管理员', editable: false, version: 1,
    permissions: ['MANAGE_ROLES'], menus: ['ROLE_SETTINGS'] }
  let employee = { code: 'COLLABORATOR', name: '商科任课教师', editable: true, version: 1, permissions: [], menus: [] }
  // 让两个主题跨越目录默认的五行分页，分别检查筛选和末页。
  const sources = Array.from({ length: 7 }, (_, index) => ({
    topic: index < 5 ? '教务' : '智慧校园', title: '办事指南 ' + (index + 1), question: '怎样核对第 ' + (index + 1) + ' 项材料？',
    fileId: 'source-' + index, versionId: 'version-' + index,
  }))

  // HTML 与静态资源仍由外层加载实际 Vue 产物；本用例的业务接口全部在内存响应。
  async function intercept(page, managerPage) {
    await page.route('**/api/v1/**', async route => {
      const path = new URL(route.request().url()).pathname.slice('/api/v1'.length)
      const send = (data, status = 200) => route.fulfill({ status, json: data })
      if (path === '/auth/refresh') return send({ accessToken: 'synthetic', mustChangePassword: false })
      if (path === '/dashboard') return send({ asOf: new Date().toISOString(), availableRequests: 0, pendingReviews: 0, expiringFiles: 0, recentUpdates: 0, expiring: [], updates: [] })
      if (path === '/me') {
        const role = managerPage ? platform : employee
        return send({ id: managerPage ? 'gl' : currentMember, name: managerPage ? platform.name : currentMember,
          email: 'member@example.invalid', roleCodes: [role.code], roleNames: [role.name], menus: role.menus, permissions: role.permissions })
      }
      if (managerPage && path === '/role-policies') return send({ roles: [platform, employee], permissions, menus })
      if (managerPage && path === '/role-policies/COLLABORATOR/preview') {
        const input = route.request().postDataJSON()
        const onlyMenu = input.permissions.join() === employee.permissions.join()
        return send({ accounts: 2, changedAccounts: onlyMenu ? 0 : 1, menuChanges: 1,
          gained: {}, lost: {}, endingShares: 0, endingShareReviews: 0, endingAiRequests: 0, endingAiApprovals: 0, impactKey: 'a'.repeat(64) })
      }
      if (managerPage && path === '/role-policies/COLLABORATOR' && route.request().method() === 'PUT') {
        const update = route.request().postDataJSON()
        writes.push(update)
        // 模拟按角色版本写入。旧草稿返回冲突，不改动新版本状态。
        if (update.version !== employee.version) return send({ code: 'CONFLICT' }, 409)
        employee = { ...employee, permissions: update.permissions, menus: update.menus, version: employee.version + 1 }
        return send(employee)
      }
      if (!managerPage && path === '/knowledge-bases') return send(hasScope
        ? [{ id: scopeId, name: '湖南工商大学知识库', mode: 'EXTRACTIVE', canRead: true, manage: false }] : [])
      if (!managerPage && hasScope && path === '/knowledge-bases/' + scopeId + '/topics')
        return send(topicsAvailable ? sources : [])
      if (!managerPage && hasScope && path === '/knowledge-bases/' + scopeId + '/web-results')
        return send({ status: 'UNAVAILABLE', answer: '', citations: [] })
      if (!managerPage && hasScope && path === '/knowledge-bases/' + scopeId + '/questions') {
        assert.equal(new URL(route.request().url()).search, '?localOnly=true')
        // 选择示例只能回填输入框，显式提交才应增加提问计数。
        questionCount++
        const entry = sources.find(item => item.question === route.request().postDataJSON().question)
        assert(entry)
        return send({ status: 'ANSWERED', retrieval: 'LEXICAL', generation: 'DISABLED', answer: ['按演练清单核对。'], citations: [entry] })
      }
      unexpected.push(path)
      return route.abort()
    })
  }
  try {
    await intercept(manager, true)
    await intercept(member, false)
    manager.setDefaultTimeout(6500)
    member.setDefaultTimeout(6500)
    await manager.goto(origin + '/settings/roles')
    await manager.getByText(/拥有固定的管理权限/).waitFor()
    assert.equal(await manager.getByRole('checkbox').count(), 0)
    assert.equal(await manager.getByRole('button', { name: '预览影响' }).count(), 0)
    await manager.getByRole('button', { name: /商科任课教师/ }).click()
    const permission = name => manager.getByRole('group', { name: '业务权限' }).getByRole('checkbox', { name })
    const menu = name => manager.getByRole('group', { name: '可见菜单' }).getByRole('checkbox', { name, exact: true })
    const save = manager.getByRole('button', { name: '预览影响' })
    const saved = manager.getByText('商科任课教师的配置已保存。', { exact: true })
    const campusMenu = menu('湖南工商大学知识库')
    const use = permission(/^使用知识库/)
    const manage = permission(/^管理知识库/)
    await permission(/^上传文件/).check()
    await manager.getByRole('status').filter({ hasText: /还需.*文件与分享/ }).waitFor()
    assert(await save.isDisabled())
    await permission(/^上传文件/).uncheck()
    await manage.check()
    await manager.getByRole('status').filter({ hasText: /还需.*使用知识库/ }).waitFor()
    await manage.uncheck()
    await campusMenu.check()
    await manager.getByRole('status').filter({ hasText: /还需.*使用知识库/ }).waitFor()
    await manage.check()
    assert(await campusMenu.isChecked() && await manage.isChecked())
    assert.equal(await use.isChecked(), false)
    await manager.getByRole('status').filter({ hasText: /还需.*使用知识库/ }).waitFor()
    assert(await save.isDisabled())
    assert.equal(writes.length, 0)
    await use.check()
    await save.click()
    await manager.getByText(/变更影响 · 商科任课教师/).waitFor()
    await manager.getByText(/云端处理 · 将关闭 0 份待审申请，停止 0 份已生效的许可/).waitFor()
    assert.equal(await manager.getByText(/如需云端处理，请重新申请/).count(), 0)
    await manager.getByRole('button', { name: '确认保存' }).click()
    await saved.waitFor()
    assert.deepEqual(new Set(writes[0].permissions), new Set(['MANAGE_KNOWLEDGE', 'USE_KNOWLEDGE']))
    assert.deepEqual(new Set(writes[0].menus), new Set(['CAMPUS_KNOWLEDGE']))
    await manager.reload()
    await manager.getByRole('button', { name: /商科任课教师/ }).click()
    assert(await campusMenu.isChecked() && await use.isChecked() && await manage.isChecked())
    console.log('通过：固定管理员只读、菜单与子权限可先勾选、提示缺少父权限、管理员明确授权后可保存，刷新保留。')

    await member.goto(origin + '/knowledge/' + scopeId)
    await member.getByRole('link', { name: '湖南工商大学知识库', exact: true }).waitFor()
    assert.equal(await member.locator('#workspace-menu a[href^="/knowledge/"]').count(), 1)
    await member.locator('#search-scope').filter({ hasText: /清洗后的搜索词.*DeepSeek/ }).waitFor()
    const directory = member.getByRole('region', { name: '可查资料' })
    await directory.getByText('7 份资料 · 2 个主题').waitFor()
    assert.equal(await directory.getByRole('listitem').count(), 5)
    await directory.getByRole('button', { name: '下一页' }).click()
    await directory.getByRole('link', { name: sources[6].title }).waitFor()
    assert.equal(await directory.getByRole('listitem').count(), 2)
    await directory.getByLabel('资料主题').selectOption('智慧校园')
    await directory.getByLabel('查找资料').fill('不存在的题名')
    await directory.getByText('没有符合条件的资料。').waitFor()
    await directory.getByLabel('查找资料').fill(sources[6].title)
    const source = directory.getByRole('link', { name: sources[6].title })
    assert.equal(await source.getAttribute('target'), '_blank')
    assert.equal(await source.getAttribute('href'), '/knowledge/hutb-public/source/' + sources[6].fileId + '/' + sources[6].versionId)
    await directory.getByLabel('查找资料').fill('第 7 项材料')
    await directory.getByText('找到 1 份资料').waitFor()
    await directory.getByRole('button', { name: '填入示例问题：' + sources[6].question }).click()
    const input = member.getByLabel('问题', { exact: true })
    assert.equal(await input.inputValue(), sources[6].question)
    assert.equal(questionCount, 0)
    await member.getByRole('button', { name: '提问' }).click()
    await member.getByRole('list', { name: '知识库来源' }).getByRole('link', { name: sources[6].title }).waitFor()
    assert.equal(questionCount, 1)
    await directory.getByRole('button', {name:'清除筛选'}).click()
    await directory.getByLabel('查找资料').fill('教务')
    await directory.getByText('找到 5 份资料').waitFor()
    const switchExample = directory.getByRole('button', { name:'填入示例问题：' + sources[0].question })
    await switchExample.click()
    await directory.getByRole('button', {name:'取消'}).press('Escape')
    assert.equal(await input.inputValue(), sources[6].question)
    await member.getByText('按演练清单核对。').waitFor()
    await switchExample.click()
    await directory.getByRole('button', {name:'确认替换'}).click()
    assert.equal(await input.inputValue(), sources[0].question)
    assert.equal(await member.getByRole('list', {name:'知识库来源'}).count(), 0)
    assert.equal(questionCount, 1)
    topicsAvailable = false
    await member.reload()
    await directory.getByText('当前账号暂无可查资料。').waitFor()
    // 切换至另一个有同一角色但无资料库成员范围的模拟账号，目录和问答都须消失。
    hasScope = false
    currentMember = 'jg'
    await member.reload()
    await member.getByText(/当前账号暂无可用的知识库范围/).waitFor()
    assert.equal(await directory.count(), 0)
    assert.equal(await input.count(), 0)
    await member.getByRole('link', { name: '湖南工商大学知识库' }).click()
    await member.getByRole('heading', { name: '湖南工商大学知识库' }).waitFor()
    await member.getByText(/当前账号暂无可用的知识库范围/).waitFor()
    // 只隐藏菜单时，成员仍有功能授权，但工作台不应补出第二个入口。
    await campusMenu.uncheck()
    await save.click()
    await manager.getByText(/变更影响 · 商科任课教师/).waitFor()
    await manager.getByRole('button', { name: '确认保存' }).click()
    await saved.waitFor()
    assert.deepEqual(writes[1].menus, [])
    assert.deepEqual(new Set(writes[1].permissions), new Set(['MANAGE_KNOWLEDGE', 'USE_KNOWLEDGE']))
    await member.reload()
    await member.getByRole('heading', { name: '暂无可用菜单' }).waitFor()
    assert.equal(await member.locator('#workspace-menu a[href^="/knowledge/"]').count(), 0)
    await campusMenu.check()
    await use.uncheck()
    assert.equal(await manage.isChecked(), false)
    assert.equal(await campusMenu.isChecked(), false)
    await save.click()
    await manager.getByText(/变更影响 · 商科任课教师/).waitFor()
    await manager.getByRole('button', { name: '确认保存' }).click()
    await saved.waitFor()
    assert.deepEqual(writes[2], { permissions: [], menus: [], version: 3, impactKey: 'a'.repeat(64) })
    await member.reload()
    await member.getByRole('heading', { name: '暂无可用菜单' }).waitFor()
    assert.equal(await member.getByRole('link', { name: /知识库/ }).count(), 0)
    assert.deepEqual(unexpected, [])
    console.log('通过：湖南工商大学知识库目录分页、主题与标题筛选、示例填入后手动提交、来源链接、无资料及无范围提示、撤权后移除菜单。')
  } finally {
    await Promise.all([member.close(), manager.close()])
  }
}
