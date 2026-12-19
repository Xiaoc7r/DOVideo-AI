import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { chromium } from 'playwright-core'
import { preview } from 'vite'

let server, browser, origin
before(async () => {
  server = await preview({
    configFile: false,
    preview: { host: '127.0.0.1', port: 0, open: false },
  })
  origin = 'http://127.0.0.1:' + server.httpServer.address().port
  const binary = process.env.CHROME_PATH
  browser = await chromium.launch(binary ? { executablePath: binary } : { channel: 'chrome' })
})
after(async () => {
  await browser?.close()
  await server?.close()
})

async function openPage(t, respond) {
  const page = await browser.newPage({ viewport: { width: 1232, height: 808 } })
  const errors = []
  const requests = []
  t.after(async () => {
    await page.close()
    assert.deepEqual(errors, [])
  })
  page.setDefaultTimeout(10000)
  page.on('pageerror', (error) => errors.push(error.message))
  page.on('request', (request) => requests.push(new URL(request.url()).pathname))
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url())
    if (url.origin === origin) {
      if (!/^\/(user|media|analysis)\//.test(url.pathname)) return route.continue()
      if (respond) return respond(route, url)
    }
    errors.push('unexpected request: ' + url.pathname)
    return route.abort()
  })
  return { page, requests }
}

test('guest loads no report code and the offline sample links evidence to the player', async (t) => {
  const { page, requests } = await openPage(t)
  await page.goto(origin)
  await page.locator('.preview-link').waitFor()
  assert.ok(!requests.some((p) => /MarkdownContent|AnalysisPanel/.test(p)))
  await page.locator('.preview-link').click()
  const video = page.locator('video')
  const cues = page.locator('.cue-list button')
  await cues.first().waitFor()
  assert.equal(await cues.count(), 5)
  await page.locator('a[href="#video-t=24"]').click()
  await page.waitForFunction(() => document.querySelector('video').currentTime >= 24)
  await video.evaluate((el) => el.pause())
  assert.match(await page.locator('.cue-list [aria-current]').innerText(), /中序遍历/)
  await page.getByRole('button', { name: '证据检索' }).click()
  await page.getByLabel('视频证据检索').fill('遍历')
  await page.locator('.evidence-search-form button').click()
  await page.locator('.evidence-search-results button').last().click()
  await page.waitForFunction(() => document.querySelector('video').currentTime >= 36)
  await video.evaluate((el) => el.pause())
  for (const width of [390, 320]) {
    await page.setViewportSize({ width, height: 720 })
    const overflow = await page
      .locator('.analysis-layout,.analysis-head,.report-scroll')
      .evaluateAll((nodes) =>
        nodes.filter((el) => el.scrollWidth > el.clientWidth + 2).map((el) => el.className),
      )
    assert.deepEqual(overflow, [])
  }
  await page.locator('.new-goal').click()
  await page.getByRole('button', { name: '返回报告' }).click()
  await page.locator('.markdown-content').waitFor()
  await page.keyboard.press('Escape')
  await video.waitFor({ state: 'detached' })
})

test('login needs separate upload confirmation and only the current run can finish the report', async (t) => {
  let observedRun
  const media = { id: 7, filename: 'course.webm', status: 'COMPLETED' }
  const { page, requests } = await openPage(t, (route, url) => {
    const ok = (data) => route.fulfill({ json: { code: 0, message: 'ok', data } })
    switch (url.pathname) {
      case '/user/login':
        return ok({ token: 'fixture', userInfo: { id: 1, nickname: '演示' } })
      case '/media/list':
        return ok([media])
      case '/media/playback':
        return ok(origin + '/tree-lesson.webm')
      case '/analysis/analysis-status':
        return ok({ state: 'NOT_STARTED' })
      case '/analysis/agent-plan':
      case '/analysis/agent-trace':
      case '/analysis/agent-evaluation':
        return ok(null)
      case '/analysis/ai':
        return route.fulfill({
          status: 202,
          headers: { 'X-Analysis-Run': 'current' },
          body: 'accepted',
        })
      case '/analysis/analysis-events':
        observedRun = url.searchParams.get('runId')
        return route.fulfill({
          contentType: 'text/event-stream',
          body: [
            { runId: 'other', state: 'COMPLETED', result: 'stale' },
            { runId: 'current', state: 'COMPLETED', result: '## 本轮报告\n\n[00:12] 第一节' },
          ]
            .map((value) => 'data: ' + JSON.stringify(value) + '\n\n')
            .join(''),
        })
      default:
        return route.abort()
    }
  })
  await page.goto(origin)
  await page.locator('#file-input').setInputFiles('public/tree-lesson.webm')
  await page.locator('#auth-username').fill('reader')
  await page.locator('#auth-password').fill('sample')
  await page.locator('.auth-action button').click()
  await page.locator('.confirm-file').getByText('取消').click()
  assert.ok(!requests.some((p) => p.includes('upload')))
  await page.locator('.ai-core').click()
  await page.locator('.agent-run-btn').click()
  await page.locator('.markdown-content').waitFor()
  assert.equal(observedRun, 'current')
  assert.equal(
    await page.locator('.markdown-content h2').textContent({ timeout: 2000 }),
    '本轮报告',
  )
  assert.equal(await page.locator('.cue-list button').count(), 1)
  assert.equal(requests.filter((p) => p === '/media/list').length, 1)
})
