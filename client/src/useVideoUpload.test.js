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
  assert.equal(upload.importingHost.value, 'example.org')
  assert.equal(upload.uploading.value, false)
  await upload.handleUrlUpload()
  assert.equal(globalThis.fetch.mock.calls.length, 1)
  upload.resetUpload()
  assert.equal(upload.importingHost.value, '')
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
