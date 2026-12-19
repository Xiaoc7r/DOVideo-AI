import test from 'node:test'
import assert from 'node:assert/strict'
import { ref } from 'vue'
import { useVideoUpload } from './useVideoUpload.js'

function setup(currentUser, demo = false) {
  const log = []
  const upload = useVideoUpload({
    currentUser: ref(currentUser),
    demo,
    openAuthModal: () => log.push('login'),
    showMsg: (msg) => log.push(msg),
    fetchList: () => log.push('refresh'),
    openAgent: () => log.push('open'),
  })
  return { ...upload, log }
}

test('guards both entry points while logged out', async () => {
  const upload = setup(null)
  await upload.startUpload({ name: 'sample.mp4' })
  upload.videoUrl.value = 'https://example.org/sample'
  await upload.handleUrlUpload()
  assert.equal(upload.log.filter((x) => x === 'login').length, 2)
  assert.equal(upload.uploading.value, false)
})

test('rejects invalid input before upload or link polling', async () => {
  const upload = setup({ id: 1 })
  await upload.startUpload({ name: 'empty.mp4', size: 0 })
  upload.videoUrl.value = 'invalid'
  await upload.handleUrlUpload()
  assert.equal(upload.log.length, 2)
  assert.equal(upload.uploading.value, false)
  assert.equal(upload.uploadAbort.value, null)
})

test('a previous session cannot complete after reset', async (t) => {
  const upload = setup({ id: 1 })
  const pending = Promise.withResolvers()
  const storage = globalThis.localStorage
  globalThis.localStorage = { getItem: () => 'fixture' }
  t.after(() => {
    if (storage === undefined) delete globalThis.localStorage
    else globalThis.localStorage = storage
  })
  t.mock.method(globalThis, 'fetch', () => pending.promise)
  upload.videoUrl.value = 'https://example.org/test'
  const done = upload.handleUrlUpload()
  assert.match(upload.importMessage.value, /example\.org/)
  assert.equal(upload.uploading.value, false)
  await upload.handleUrlUpload()
  assert.equal(globalThis.fetch.mock.calls.length, 1)
  upload.resetUpload()
  assert.equal(upload.importMessage.value, '')
  pending.resolve(Response.json({ code: 0, data: { media: { id: 9 } } }))
  await done
  assert.equal(upload.log.includes('refresh'), false)
  assert.equal(upload.log.includes('open'), false)
  assert.equal(upload.videoUrl.value, '')
  assert.equal(upload.uploadProgress.value.filename, '')
  assert.equal(upload.uploading.value, false)
})

test('guest file waits for confirmation and cancel drops the in-memory reference', async () => {
  const currentUser = ref(null)
  const events = []
  const upload = useVideoUpload({
    currentUser,
    demo: true,
    openAuthModal: () => events.push('login'),
    showMsg: (m) => events.push(m),
  })
  const video = new File(['abc'], 'guest.webm')
  await upload.startUpload(video)
  assert.equal(upload.pendingFile.value, video)
  currentUser.value = { id: 5 }
  assert.deepEqual(events, ['login'])
  upload.clearSelection()
  await upload.confirmSelection()
  assert.deepEqual(events, ['login'])
  assert.equal(upload.pendingFile.value, null)
  currentUser.value = null
  await upload.startUpload(video)
  currentUser.value = { id: 5 }
  await upload.confirmSelection()
  assert.equal(upload.pendingFile.value, null)
  assert.match(events.at(-1), /模拟完成/)
})

test('failed tracking can resume after refresh with only an account-scoped job ID', async (t) => {
  const storage = new Map()
  const prior = [globalThis.localStorage, globalThis.sessionStorage]
  globalThis.localStorage = { getItem: () => 'token' }
  globalThis.sessionStorage = {
    getItem: (k) => storage.get(k),
    setItem: (k, v) => storage.set(k, v),
    removeItem: (k) => storage.delete(k),
  }
  t.after(() => {
    ;[globalThis.localStorage, globalThis.sessionStorage] = prior
  })
  t.mock.method(globalThis, 'setTimeout', (fn) => fn())
  const paths = []
  let available = false
  t.mock.method(globalThis, 'fetch', async (url, opts) => {
    paths.push(opts.method || 'GET')
    if (opts.method === 'POST') return Response.json({ state: 'QUEUED', id: 'job123' })
    assert.match(url, /jobs\/job123$/)
    if (!available) throw new TypeError('network down')
    return Response.json({ state: 'COMPLETED', id: 'job123', media: { id: 33 } })
  })
  const first = setup({ id: 1 })
  first.videoUrl.value = 'https://example.org/private?secret=fixture'
  await first.handleUrlUpload()
  assert.equal(first.importPaused.value, true)
  assert.equal(paths.length, 6)
  assert.equal(storage.size, 1)
  assert.ok(![...storage.values()][0].includes('example.org'))
  first.resetUpload()
  await setup({ id: 2 }).resumeImport()
  assert.equal(paths.length, 6)
  const next = setup({ id: 1 })
  available = true
  await next.resumeImport()
  assert.equal(next.log.includes('refresh'), true)
  assert.equal(next.log.includes('open'), false)
  assert.equal(paths.length, 7)
  assert.equal(paths.filter((p) => p === 'POST').length, 1)
  assert.equal(storage.size, 0)
})
