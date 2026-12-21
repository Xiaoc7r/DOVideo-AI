import test from 'node:test'
import assert from 'node:assert/strict'
import { effectScope, ref } from 'vue'
import { useTaskOverview, mergeTasks } from './useTaskOverview.js'
const task = {
  id: 3,
  type: 'ai',
  filename: 'test.mp4',
  goal: 'a:b',
  mode: 'GENERAL',
  runId: 'run',
  state: 'QUEUED',
}
const flush = () => new Promise((resolve) => setImmediate(resolve))

function setup(t, respond) {
  globalThis.document = new EventTarget()
  globalThis.localStorage = { getItem: () => 'token' }
  globalThis.fetch = respond
  const currentUser = ref(null),
    streaming = ref([]),
    pending = ref([])
  const scope = effectScope()
  const model = scope.run(() => useTaskOverview({ currentUser, streaming, pending, demo: false }))
  t.after(() => scope.stop())
  return { ...model, currentUser, streaming, pending }
}

test('same-video goals and modes stay separate, live state wins over a duplicate snapshot', () => {
  const text = { type: 'text', id: 3 }
  const result = mergeTasks(
    [task, text, { ...task, goal: 'b' }, { ...task, mode: 'REVIEW' }],
    [{ ...task, state: 'PROCESSING' }, text],
  )
  assert.equal(result.length, 4)
  assert.equal(result[0].state, 'PROCESSING')
})

test('no stale snapshot can enter a different account even when fetch ignores cancellation', async (t) => {
  const late = Promise.withResolvers()
  let requests = 0
  const m = setup(t, async () => (++requests === 1 ? late.promise : Response.json([])))
  m.currentUser.value = { id: 1 }
  m.currentUser.value = { id: 2 }
  late.resolve(Response.json([task]))
  await flush()
  assert.deepEqual(m.active.value, [])
  assert.deepEqual(m.ended.value, [])
  assert.equal(requests, 2)
})

test('hidden pages pause snapshots, reconnects coalesce, completed tasks are read-only hints', async (t) => {
  let calls = 0
  const m = setup(t, async () => Response.json(++calls === 1 ? [task] : []))
  document.hidden = true
  m.currentUser.value = { id: 1 }
  assert.equal(calls, 0)
  document.hidden = false
  document.dispatchEvent(new Event('visibilitychange'))
  void m.refresh()
  await flush()
  assert.equal(calls, 1)
  assert.equal(m.active.value.length, 1)
  await m.refresh()
  assert.equal(m.ended.value[0].state, 'ENDED')
  assert.equal(m.active.value.length, 0)
  m.clearRecent()
  assert.equal(m.ended.value.length, 0)
})

test('snapshot errors preserve jobs, terminal events and deletion fence off slow replies', async (t) => {
  const late = Promise.withResolvers()
  let calls = 0
  const m = setup(t, async () => {
    calls++
    if (calls === 1) return Response.json([task])
    if (calls === 2) throw new Error('offline')
    return late.promise
  })
  m.currentUser.value = { id: 1 }
  await flush()
  await m.refresh()
  assert.equal(m.error.value, true)
  assert.equal(m.active.value.length, 1)
  const pending = m.refresh()
  m.finish({ ...task, state: 'COMPLETED' })
  assert.equal(m.ended.value.length, 1)
  m.forget(3)
  late.resolve(Response.json([task]))
  await pending
  assert.equal(m.active.value.length, 0)
  assert.equal(m.ended.value.length, 0)
  m.park(task)
  m.streaming.value = [task]
  assert.equal(m.active.value.length, 1)
  m.currentUser.value = null
  m.streaming.value = []
  assert.equal(m.active.value.length, 0)
})
