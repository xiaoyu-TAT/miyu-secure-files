/** 配套临时服务的端到端计时。每档预热一次，随后取二十次整页导航，毫秒向上取整。 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { readFileSync } from 'node:fs'
const { firefox } = createRequire(resolve(process.env.MIYU_PLAYWRIGHT_DIR, 'package.json'))('playwright')
const { port, roles, rows } = JSON.parse(readFileSync(0, 'utf8'))
assert(Number.isSafeInteger(port) && port > 1024 && port <= 65535)
const origin = 'https://127.0.0.1:' + port
const browser = await firefox.launch()
try {
  const context = await browser.newContext({ ignoreHTTPSErrors:true, reducedMotion:'reduce', locale:'zh-CN' })
  await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())
  await context.addCookies([{ name:'refreshToken', value:roles.owner, domain:'127.0.0.1', path:'/api/v1/auth',
    httpOnly:true, secure:true, sameSite:'Lax' }])
  const page = await context.newPage()
  page.setDefaultTimeout(60000)
  const list = '/api/v1/shares'
  let requested
  page.on('request', request => {
    if (new URL(request.url()).pathname === list) requested = performance.now()
  })
  const interactive = []
  const api = []
  for (let index = 0; index <= 20; index++) {
    const response = page.waitForResponse(r => new URL(r.url()).pathname === list)
    const started = performance.now()
    await page.goto(origin + '/shares')
    const result = await (await response).json()
    const elapsed = performance.now() - requested
    await page.locator('.records button:not(:disabled)').first().waitFor()
    const ready = performance.now() - started
    assert.equal(result.total, rows)
    assert.equal(result.items.length, 20)
    if (index) { api.push(Math.ceil(elapsed)); interactive.push(Math.ceil(ready)) }
  }
  // 使用最近秩计算两个分位数，输出只含聚合时间。
  for (const values of [api,interactive]) values.sort((a,b) => a - b)
  process.stdout.write([api[9],api[18],interactive[9]].join(' '))
} catch {
  process.stdout.write('measurement_error')
  process.exitCode = 1
} finally { await browser.close() }
