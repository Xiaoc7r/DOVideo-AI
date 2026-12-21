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
      case '/analysis/active-tasks':
        return route.fulfill({ json: [] })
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

async function signIn(page) {
  await page.goto(origin)
  await page.locator('.auth-btn').click()
  await page.locator('#auth-username').fill('reader')
  await page.locator('#auth-password').fill('sample')
  await page.locator('.auth-action button').click()
  await page.locator('.logout-btn').waitFor()
}

test('refresh follows the import receipt without storing the submitted URL or issuing a second POST', async (t) => {
  const calls = []
  const { page } = await openPage(t, (route, url) => {
    const ok = (data) => route.fulfill({ json: { code: 0, message: 'ok', data } })
    switch (url.pathname) {
      case '/user/login':
        return ok({ token: 'fixture', userInfo: { id: 3, nickname: '用户' } })
      case '/analysis/active-tasks':
        return route.fulfill({ json: [] })
      case '/media/list':
        return ok(
          calls.includes('GET') ? [{ id: 1, filename: 'restored.webm', status: 'COMPLETED' }] : [],
        )
      case '/media/upload-url/jobs':
        calls.push(route.request().method())
        return ok({ state: 'QUEUED', id: 'import-1' })
      case '/media/upload-url/jobs/import-1':
        calls.push(route.request().method())
        return ok({ state: 'COMPLETED', media: { id: 1 }, id: 'import-1' })
      default:
        return route.abort()
    }
  })
  await signIn(page)
  await page
    .getByLabel('视频链接', { exact: true })
    .fill('https://example.org/private?token=private-test')
  await page.getByLabel('导入视频链接').click()
  await page.waitForFunction(() => JSON.stringify(sessionStorage).includes('import-1'))
  assert.ok(!(await page.evaluate(() => JSON.stringify(sessionStorage).includes('private-test'))))
  await page.reload()
  await page.locator('.media-row').filter({ hasText: 'restored.webm' }).waitFor()
  assert.deepEqual(calls, ['POST', 'GET'])
  assert.ok(!(await page.evaluate(() => JSON.stringify(sessionStorage).includes('import-1'))))
  assert.equal(await page.locator('.analysis-panel').count(), 0)
})

test('changing media during classification keeps the first task alive and the second editor untouched', async (t) => {
  const pending = Promise.withResolvers()
  const submitted = []
  const { page } = await openPage(t, async (route, url) => {
    const ok = (data) => route.fulfill({ json: { code: 0, message: 'ok', data } })
    switch (url.pathname) {
      case '/user/login':
        return ok({ token: 'fixture', userInfo: { id: 2, nickname: '用户' } })
      case '/analysis/active-tasks':
        return route.fulfill({ json: [] })
      case '/media/list':
        return ok(
          [1, 2].map((id) => ({ id, filename: 'course-' + id + '.webm', status: 'COMPLETED' })),
        )
      case '/media/playback':
        return ok(origin + '/tree-lesson.webm')
      case '/analysis/analysis-status':
        return ok({ state: 'NOT_STARTED' })
      case '/analysis/route':
        await pending.promise
        return ok({ mode: 'LEARNING' })
      case '/analysis/ai':
        submitted.push([url.searchParams.get('id'), url.searchParams.get('mode')])
        return route.fulfill({
          status: 202,
          headers: { 'X-Analysis-Run': 'first' },
          body: 'accepted',
        })
      case '/analysis/analysis-events':
        return route.fulfill({
          contentType: 'text/event-stream',
          body: 'data: {"runId":"first","state":"COMPLETED","result":"First report"}\n\n',
        })
      default:
        return route.abort()
    }
  })
  try {
    await signIn(page)
    await page.locator('.ai-core').first().click()
    await page.locator('.agent-mode-row button').filter({ hasText: '自动' }).click()
    const routing = page.waitForRequest((r) => r.url().includes('/analysis/route'))
    await page.locator('.agent-run-btn').click()
    await routing
    await page.keyboard.press('Escape')
    await page.locator('.media-row').first().getByText('提交中').waitFor()
    await page.locator('.ai-core').last().click()
    const goal = page.locator('.agent-composer textarea')
    await goal.fill('another question')
    pending.resolve()
    await page.locator('.notification-bar').filter({ hasText: 'course-1.webm' }).waitFor()
    assert.deepEqual(submitted, [['1', 'LEARNING']])
    assert.equal(await goal.inputValue(), 'another question')
    assert.equal(await page.locator('.markdown-content').count(), 0)
  } finally {
    pending.resolve()
  }
})

test('an authenticated reload recovers off-page jobs across narrow screens without repeating POST', async (t) => {
  const calls = []
  const name = '计算机网络期末复习 · ' + '传输层'.repeat(18) + '.mp4'
  const tasks = [
    {
      id: 51,
      filename: name,
      type: 'ai',
      mode: 'REVIEW',
      goal: '核对握手顺序和时间戳',
      runId: 'origin',
      state: 'RETRYING',
    },
    {
      id: 51,
      filename: name,
      type: 'ai',
      mode: 'LEARNING',
      goal: '整理笔记和练习题',
      runId: 'another',
      state: 'PROCESSING',
    },
    { id: 77, filename: '组会记录.mp4', type: 'text', state: 'ACTIVE' },
  ]
  const { page } = await openPage(t, async (route, url) => {
    const ok = (data) => route.fulfill({ json: { code: 0, message: 'ok', data } })
    if (url.pathname !== '/user/login') calls.push([route.request().method(), url])
    switch (url.pathname) {
      case '/user/login':
        return ok({ token: 'fixture', userInfo: { id: 2, nickname: '用户' } })
      case '/media/list':
        return ok([{ id: 1, filename: '第一页的视频.webm', status: 'COMPLETED' }])
      case '/analysis/active-tasks':
        return ok(tasks)
      case '/media/playback':
        return ok(origin + '/tree-lesson.webm')
      case '/analysis/analysis-status':
        return ok({ state: 'COMPLETED', runId: 'origin', result: '恢复指定的分析结果' })
      case '/analysis/transcription-status':
        return ok({ state: 'FAILED', message: '本次转写未完成' })
      case '/analysis/agent-plan':
      case '/analysis/agent-trace':
      case '/analysis/agent-evaluation':
        return ok(null)
      case '/user/logout':
        return ok(null)
      default:
        return route.abort()
    }
  })
  await signIn(page)
  await page.reload()
  const rows = page.locator('.task-row')
  await rows.last().waitFor()
  assert.equal(await rows.count(), 3)
  await page.locator('.task-overview summary').click()
  await rows.first().waitFor({ state: 'hidden' })
  await page.getByRole('button', { name: '后台任务 3' }).click()
  await rows.first().waitFor()
  assert.equal(
    await page.locator('.task-overview summary').evaluate((el) => el === document.activeElement),
    true,
  )
  for (const width of [1232, 390, 320]) {
    await page.setViewportSize({ width, height: 780 })
    assert.equal(
      await page.locator('.task-overview').evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
      true,
    )
    assert.equal(
      await rows.evaluateAll((els) => els.every((el) => el.scrollWidth <= el.clientWidth + 1)),
      true,
    )
  }
  await rows.first().focus()
  await page.keyboard.press('Enter')
  await page.getByText('恢复指定的分析结果', { exact: true }).first().waitFor()
  const status = calls.find(([, url]) => url.pathname === '/analysis/analysis-status')[1]
  assert.equal(status.searchParams.get('mode'), 'REVIEW')
  assert.equal(status.searchParams.get('id'), '51')
  assert.equal(status.searchParams.get('goal'), tasks[0].goal)
  await page.keyboard.press('Escape')
  await rows.last().click()
  await page.getByText('本次转写未完成', { exact: true }).first().waitFor()
  assert.ok(calls.every(([method]) => method === 'GET'))
  await page.keyboard.press('Escape')
  await page.locator('.logout-btn').click()
  await page.locator('.task-overview').waitFor({ state: 'detached' })
})
