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
