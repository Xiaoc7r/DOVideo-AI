import test from 'node:test'
import assert from 'node:assert/strict'
import { importVideo } from '../lib/linkImport.js'

test('one submission, progressively fewer checks for long imports', async (t) => {
  const delays = []
  let now = 0
  t.mock.method(Date, 'now', () => now)
  t.mock.method(globalThis, 'setTimeout', (fn, ms) => {
    delays.push(ms)
    now += ms
    fn()
  })
  let submissions = 0
  const video = await importVideo(
    async (path, options) => {
      if (options?.method === 'POST') submissions++
      else assert.equal(path, '/media/upload-url/jobs/a%2Fb')
      return now >= 70000
        ? { state: 'COMPLETED', media: { id: 42 } }
        : { state: 'QUEUED', id: 'a/b' }
    },
    {},
    () => true,
  )
  assert.equal(submissions, 1)
  assert.deepEqual(video, { id: 42 })
  assert.equal(delays.length, 20)
  assert.deepEqual([...new Set(delays)], [1500, 5000, 10000])
})

test('changing sessions during the delay prevents further status requests', async (t) => {
  let active = true
  t.mock.method(globalThis, 'setTimeout', (fn) => {
    active = false
    fn()
  })
  const request = t.mock.fn(async () => ({ state: 'QUEUED', id: 7 }))
  await assert.rejects(
    importVideo(request, {}, () => active),
    { name: 'AbortError' },
  )
  assert.equal(request.mock.callCount(), 1)
})

test('transient status errors retry the original receipt without replaying POST', async (t) => {
  const delays = []
  const retries = []
  t.mock.method(globalThis, 'setTimeout', (fn, ms) => {
    delays.push(ms)
    fn()
  })
  const requests = []
  const result = await importVideo(
    async (path, options) => {
      requests.push([path, options?.method || 'GET'])
      switch (requests.length) {
        case 1:
          return { state: 'QUEUED', id: 'abc' }
        case 2:
          throw new TypeError('offline')
        case 3:
          throw Object.assign(new Error('busy'), { status: 503 })
        default:
          return { state: 'COMPLETED', id: 'abc', media: { id: 99 } }
      }
    },
    {},
    () => true,
    { onRetry: (count) => retries.push(count) },
  )
  assert.deepEqual(result, { id: 99 })
  assert.deepEqual(
    requests.map((r) => r[1]),
    ['POST', 'GET', 'GET', 'GET'],
  )
  assert.ok(requests.slice(1).every(([path]) => path.endsWith('/abc')))
  assert.deepEqual(delays, [1500, 1500, 3000])
  assert.deepEqual(retries, [1, 2, 0])
})

test('terminal status, rejected submissions and mismatched receipts never retry', async (t) => {
  const resume = { id: 'old', startedAt: Date.now() }
  for (const status of [400, 401, 403, 404, 410]) {
    const request = t.mock.fn(async () => {
      throw Object.assign(new Error('permanent'), { status })
    })
    await assert.rejects(
      importVideo(request, null, () => true, { resume }),
      { status },
    )
    assert.equal(request.mock.callCount(), 1)
  }
  const create = t.mock.fn(async () => {
    throw new Error('no receipt')
  })
  await assert.rejects(
    importVideo(create, {}, () => true),
    /no receipt/,
  )
  assert.equal(create.mock.callCount(), 1)
  await assert.rejects(
    importVideo(
      async () => ({ state: 'COMPLETED', id: 'wrong', media: { id: 7 } }),
      null,
      () => true,
      { resume },
    ),
    /编号不匹配/,
  )
})
test('time spent away consumes the same timeout and logout cancels a sleeping poll', async () => {
  const resume = { id: 'job', startedAt: Date.now() - 52 * 60 * 1000 }
  await assert.rejects(
    importVideo(
      () => assert.fail(),
      null,
      () => true,
      { resume },
    ),
    /超时/,
  )
  const abort = new AbortController()
  const pending = importVideo(
    async () => ({ state: 'QUEUED', id: 'job' }),
    {},
    () => true,
    { signal: abort.signal },
  )
  await Promise.resolve()
  abort.abort()
  await assert.rejects(pending, { name: 'AbortError' })
})
