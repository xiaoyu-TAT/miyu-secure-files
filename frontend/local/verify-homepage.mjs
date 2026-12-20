/** 使用编译产物在隔离 Firefox 中检查首页。所有资源与接口均由本机夹具提供，不读取账号或后端配置。 */
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { mkdir } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../../', import.meta.url))
const dist = process.env.MIYU_FRONTEND_DIST ?? process.env.MIYU_UI_DIST ?? resolve(root, 'frontend/dist')
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR ?? root, 'package.json'))('playwright')
const desktop = { width: 1440, height: 900 }
const phone = { width: 390, height: 844 }

/** 只截图本机合成页面，遮住图片验证码。隐私说明须支持键盘进入、退出和焦点恢复。 */
async function checkNotice({ page, state, button }, size) {
  const trigger = button('隐私说明')
  const modal = page.getByRole('dialog', { name: '隐私说明' })
  // 记录打开说明前的验证码请求数，关闭弹窗后应保持不变，避免打断正在填写的表单。
  const before = state.challenges
  await trigger.press('Enter')
  await modal.waitFor()
  const text = await modal.innerText()
  // 目录按成员号区分同名者。保留真实披露和两种会话的边界，避免旧提示误导用户。
  for (const label of ['来源 IP', '申请人或收件人', '姓名和成员号', '内部编号', '8 小时', '7 天',
    'DeepSeek', '查阅、更正或删除']) assert(text.includes(label), '隐私说明缺少 ' + label)
  assert(!text.includes('只显示姓名'))
  assert(await modal.evaluate(el => el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().right <= innerWidth))
  const output = process.env.MIYU_BROWSER_EVIDENCE_DIRECTORY
  if (output) {
    await mkdir(output, { recursive: true })
    // 保持灯塔动画的原生状态，避免截图工具取消无限动画，影响后续暂停/恢复验证。
    await page.screenshot({ path: resolve(output, 'privacy-' + size + '.png'),
      mask: [page.locator('.captcha-refresh')], maskColor: '#353539' })
  }
  if (size === 'desktop') await page.keyboard.press('Escape')
  else await button('关闭隐私说明').click()
  await modal.waitFor({ state: 'hidden' })
  assert(await trigger.evaluate(el => el === document.activeElement))
  assert.equal(state.challenges, before)
  assert.equal(state.logins + state.changes + state.unexpected, 0)
}

/** 每种视窗独立建页，避免缓存掩盖窄屏误下载桌面插画。敏感字段仅在内存中比对，不写入断言文本。 */
async function open(browser, viewport, secure = true) {
  const origin = (secure ? 'https' : 'http') + '://homepage.test'
  const page = await browser.newPage({ viewport, locale: 'zh-CN', serviceWorkers: 'block' })
  page.setDefaultTimeout(5000)
  const images = new Set()
  const state = { images, challenges: 0, logins: 0, changes: 0, unexpected: 0, previous: randomUUID(), next: randomUUID() }
  page.on('pageerror', () => { state.unexpected++ })
  // 仅在隔离页面生成固定的合成验证码图，配合下方模拟接口检查换图与输入流程。
  const image = await page.evaluate(() => {
    const canvas = document.createElement('canvas')
    canvas.width = 112
    canvas.height = 36
    const pen = canvas.getContext('2d')
    pen.font = '24px monospace'
    pen.fillStyle = 'white'
    pen.fillText('A2B6', 14, 26)
    return canvas.toDataURL('image/png')
  })
  await page.context().route('**/*', route => {
    const req = route.request()
    const { origin: target, pathname } = new URL(req.url())
    const reject = () => { state.unexpected++; return route.abort() }
    if (target !== origin) return reject()
    if (req.method() === 'GET' && /^\/assets\/[\w.-]+$/.test(pathname)) {
      if (req.resourceType() === 'image') images.add(pathname)
      return route.fulfill({ path: resolve(dist, '.' + pathname) })
    }
    if (req.isNavigationRequest() && pathname === '/') return route.fulfill({ path: resolve(dist, 'index.html') })
    const request = req.method() + ' ' + pathname
    // HTTP 首页仅允许健康探测。实际登录预期只在 HTTPS 分支出现，未列出的调用均计入失败。
    if (!secure) return request === 'GET /actuator/health' ? route.fulfill({ json: { status: 'UP' } }) : reject()
    if (request === 'POST /api/v1/auth/refresh') return route.fulfill({ status: 401, json: { code: 'UNAUTHENTICATED' } })
    if (request === 'POST /api/v1/auth/captcha') {
      state.challenges++
      state.id = randomUUID()
      return route.fulfill({ json: { challengeId: state.id, image, expiresIn: 120 } })
    }
    if (request === 'POST /api/v1/auth/login') {
      state.logins++
      const { loginName, password, captchaId, captchaAnswer } = req.postDataJSON()
      if (loginName !== 'sample' || password !== state.previous || captchaId !== state.id || captchaAnswer !== 'A2B6') return reject()
      return route.fulfill({ json: { accessToken: randomUUID(), mustChangePassword: true } })
    }
    if (request === 'PUT /api/v1/me/password') {
      state.changes++
      const { currentPassword, newPassword } = req.postDataJSON()
      if (currentPassword !== state.previous || newPassword !== state.next) return reject()
      return route.fulfill({ status: 204 })
    }
    return reject()
  })
  await page.goto(origin)
  await page.getByRole('heading', { name: '登录工作台', exact: true }).waitFor()
  const button = name => page.getByRole('button', { name, exact: true })
  const field = label => page.getByLabel(label, { exact: true })
  if (secure) await page.getByRole('img', { name: '四位字母数字验证码' }).waitFor()
  const action = secure ? button('登录') : page.getByRole('link', { name: '前往安全登录' })
  await action.waitFor()
  assert(await action.evaluate(el => {
    const rect = el.getBoundingClientRect()
    return document.documentElement.scrollWidth <= innerWidth && rect.top >= 0 && rect.bottom <= innerHeight
  }), '首页须无横向溢出，主操作须完整出现在首屏')
  return { page, button, field, state }
}

const browser = await firefox.launch()
try {
  const wide = await open(browser, desktop)
  await checkNotice(wide, 'desktop')
  const art = await wide.page.evaluate(() => [...document.images].find(img => img.naturalWidth >= 900)?.currentSrc)
  assert(art && wide.state.images.has(new URL(art).pathname), '桌面主视觉未加载')
  // 帮助说明独立于登录。暂停后用键盘切换章节，灯束和已输入的账号都必须保持不变。
  await wide.field('账号或邮箱').fill('sample')
  const scene = wide.page.locator('.scenery')
  const bearing = () => scene.locator('.bearing').evaluate(el => getComputedStyle(el).transform)
  await wide.button('暂停灯塔动画').click()
  await wide.page.waitForFunction(() => document.querySelector('.beam').getAnimations()[0]?.playState === 'paused')
  const paused = await bearing()
  await wide.button('下一条介绍').press('Enter')
  await wide.page.getByRole('button', { name: '访问审批' }).and(wide.page.locator('[aria-current="true"]')).waitFor()
  assert.equal(await bearing(), paused)
  assert.equal(await wide.field('账号或邮箱').inputValue(), 'sample')
  await wide.button('播放灯塔动画').click()
  await wide.page.waitForFunction(() => document.querySelector('.beam').getAnimations()[0]?.playState === 'running')
  await wide.page.emulateMedia({ reducedMotion: 'reduce' })
  // Firefox 接收偏好变更后可能在下一帧才清理上一步的过渡，先等旧动画结束再测新交互。
  await wide.page.waitForFunction(() => document.querySelector('.island').getAnimations({ subtree: true }).length === 0)
  await wide.button('上一条介绍').click()
  assert.equal(await wide.page.locator('.island').evaluate(el => el.getAnimations({ subtree: true }).length), 0)
  assert.equal(wide.state.logins, 0)
  assert.equal(wide.state.unexpected, 0)
  await wide.page.close()

  const { page, button, field, state } = await open(browser, phone)
  await checkNotice({ page, button, state }, 'mobile')
  assert(!state.images.has(new URL(art).pathname), '窄屏不应请求桌面主视觉')
  const account = field('账号或邮箱')
  const password = field('密码')
  const captcha = field('图片验证码')
  await account.press('Enter')
  await page.getByText('请输入账号或邮箱。', { exact: true }).waitFor()
  assert(await account.evaluate(el => el === document.activeElement))
  await account.fill('sample')
  await password.fill(state.previous)
  await button('显示密码').click()
  assert.equal(await password.getAttribute('type'), 'text')
  await button('隐藏密码').click()
  assert.equal(await password.getAttribute('type'), 'password')
  await captcha.fill('A')
  await captcha.press('Enter')
  await page.getByText('请输入图中的 4 位字母和数字。', { exact: true }).waitFor()
  assert.equal(state.logins, 0)
  await button('换一张验证码').press('Enter')
  await page.waitForFunction(() => document.activeElement?.id === 'captcha-answer' && !document.activeElement.value)
  assert.equal(state.challenges, 2)
  await captcha.fill('A2B6')
  await captcha.press('Enter')

  // 强制改密前后均应清空上一次输入，避免明文开关或旧值跨步骤遗留。
  await page.getByRole('heading', { name: '修改初始密码' }).waitFor()
  const current = field('当前密码')
  const next = field('新密码')
  assert(!(await current.inputValue()) && !(await next.inputValue()))
  await current.fill(state.previous)
  await next.fill(state.next)
  await button('显示新密码').click()
  assert.equal(await next.getAttribute('type'), 'text')
  assert.equal(await current.getAttribute('type'), 'password')
  await button('保存密码').click()
  await page.getByText('密码已更新，请重新登录。', { exact: true }).waitFor()
  assert(!(await password.inputValue()) && !(await captcha.inputValue()))
  assert.equal(await password.getAttribute('type'), 'password')
  assert.equal(state.logins, 1)
  assert.equal(state.changes, 1)
  assert.equal(state.unexpected, 0)
  await page.close()

  // HTTP 只检查链接目的地，不跟随至真实 HTTPS 服务。
  const preview = await open(browser, phone, false)
  assert.equal(await preview.page.getByRole('button', { name: '隐私说明' }).count(), 0)
  const link = name => preview.page.getByRole('link', { name, exact: true })
  assert.equal(await preview.page.locator('input').count(), 0)
  assert.equal(await link('前往安全登录').getAttribute('href'), 'https://localhost:8443/')
  await link('查看本机角色预览').click()
  await preview.page.getByRole('heading', { name: '文件工作台', exact: true }).waitFor()
  await preview.page.getByText('服务可用', { exact: true }).waitFor()
  assert.equal(preview.state.unexpected, 0)
  console.log('首页受控 Firefox 验收通过，覆盖桌面与窄屏、暂停与减弱动态效果、键盘校验、换图、密码显隐、强制改密和 HTTP 角色预览。')
} finally { await browser.close() }
