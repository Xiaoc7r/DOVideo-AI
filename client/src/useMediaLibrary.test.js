import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { ref } from 'vue'
import { useMediaLibrary } from './useMediaLibrary.js'

const json = (data) => Response.json({ code: 0, message: 'ok', data })
const page = Array.from({ length: 24 }, (_, i) => ({ id: 48 - i, filename: 'Lecture ' + i }))
beforeEach(() => {
  globalThis.localStorage = { getItem: () => 'token' }
})

test('new searches abort old requests and late responses cannot replace newer results', async (t) => {
  const pending = Promise.withResolvers()
  const library = useMediaLibrary(ref({ id: 1 }))
  let firstSignal
  const request = t.mock.method(globalThis, 'fetch', (url, { signal }) => {
    if (!firstSignal) {
      firstSignal = signal
      return pending.promise
    }
    assert.equal(new URL(url, 'https://example.org').searchParams.get('query'), 'a&b')
    return json([{ id: 2 }])
  })
  const first = library.fetchList()
  library.searchQuery.value = 'a'
  assert.equal(firstSignal.aborted, true)
  library.searchQuery.value = ' a&b '
  await library.fetchList()
  pending.resolve(json(page))
  await first
  assert.deepEqual(library.list.value, [{ id: 2 }])
  assert.equal(library.hasMore.value, false)
  assert.equal(library.listLoading.value, false)
  assert.equal(request.mock.callCount(), 2)
})

test('page failure preserves previous rows, retry uses the same cursor and reset cancels scheduled queries', async (t) => {
  const library = useMediaLibrary(ref({ id: 1 }))
  const paths = []
  t.mock.method(globalThis, 'fetch', (url) => {
    paths.push(url)
    if (paths.length === 1) return json(page)
    if (paths.length === 2) throw new Error('offline')
    return json([{ id: 24 }])
  })
  await library.fetchList()
  assert.equal(library.hasMore.value, true)
  await library.fetchList({ more: true })
  assert.equal(library.list.value.length, 24)
  assert.match(library.listError.value, /无法连接后端服务/)
  await library.retryList()
  assert.match(paths[1], /before=25/)
  assert.equal(paths[1], paths[2])
  assert.equal(library.list.value.length, 25)
  assert.equal(library.hasMore.value, false)
  assert.equal(library.listError.value, '')
  library.removeMedia(24)
  assert.equal(library.list.value.length, 24)
  library.searchQuery.value = 'pending'
  library.resetLibrary()
  assert.equal(library.listLoading.value, false)
  assert.equal(library.searchQuery.value, '')
  assert.deepEqual(library.list.value, [])
})

test('sample filtering stays local, case-insensitive and non-destructive', async (t) => {
  const network = t.mock.method(globalThis, 'fetch')
  const library = useMediaLibrary(ref({ id: 1 }), true)
  library.list.value = page
  library.searchQuery.value = 'LECTURE 23'
  await library.fetchList()
  assert.equal(library.visibleList.value.length, 1)
  library.searchQuery.value = ''
  assert.equal(library.visibleList.value.length, page.length)
  assert.equal(network.mock.callCount(), 0)
})
