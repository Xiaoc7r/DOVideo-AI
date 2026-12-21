import test from 'node:test'
import assert from 'node:assert/strict'
import { isTerminalStatus } from '../../extension/lib/sseRetry.js'
import { createTaskStreams } from './taskEvents.js'

const flush = () => new Promise((resolve) => setImmediate(resolve))

async function until(predicate) {
  for (let i = 0; i < 30 && !predicate(); i += 1) await flush()
  assert.ok(predicate(), 'stream did not reach the expected state')
}

test('SSE only retries recoverable HTTP statuses', () => {
  assert.equal(isTerminalStatus(400), true)
  assert.equal(isTerminalStatus(404), true)
  assert.equal(isTerminalStatus(408), false)
  assert.equal(isTerminalStatus(429), false)
  assert.equal(isTerminalStatus(500), false)
})

test('stopping during an event drops remaining buffered events and cancels the reader', async () => {
  globalThis.localStorage = { getItem: () => 'token' }
  let cancelled = false
  const body = new ReadableStream({
    start(controller) {
      controller.enqueue(
        new TextEncoder().encode('data: {"state":"PROCESSING"}\n\ndata: {"state":"COMPLETED"}\n\n'),
      )
    },
    cancel() {
      cancelled = true
    },
  })
  globalThis.fetch = async () =>
    new Response(body, { headers: { 'Content-Type': 'text/event-stream' } })
  const streams = createTaskStreams()
  const events = []
  streams.start(1, 'ai', 'goal', '/events', (event) => {
    events.push(event.state)
    streams.stopAll()
  })
  await until(() => cancelled)
  assert.deepEqual(events, ['PROCESSING'])
  assert.equal(streams.hasMedia(1), false)
})

test('a terminal event releases an open transport without waiting for server EOF', async () => {
  globalThis.localStorage = { getItem: () => 'token' }
  let cancelled = false
  const body = new ReadableStream({
    start(controller) {
      controller.enqueue(
        new TextEncoder().encode('data: {"state":"COMPLETED","result":"done"}\n\n'),
      )
    },
    cancel() {
      cancelled = true
    },
  })
  globalThis.fetch = async () =>
    new Response(body, { headers: { 'Content-Type': 'text/event-stream' } })
  const streams = createTaskStreams()
  const events = []
  streams.start(1, 'ai', 'goal', '/events', (event) => events.push(event.result))
  await until(() => cancelled && !streams.hasMedia(1))
  assert.deepEqual(events, ['done'])
})

test('a stopped pending request cannot report a late terminal HTTP error', async () => {
  globalThis.localStorage = { getItem: () => 'token' }
  let respond
  globalThis.fetch = () =>
    new Promise((resolve) => {
      respond = resolve
    })
  const streams = createTaskStreams()
  const errors = []
  streams.start(
    1,
    'ai',
    'goal',
    '/events',
    () => {},
    (error) => errors.push(error),
  )
  streams.stopAll()
  respond(new Response('missing', { status: 404 }))
  await flush()
  assert.deepEqual(errors, [])
})

test('a fourth stream parks the oldest background job without stealing the focused stream', async () => {
  globalThis.localStorage = { getItem: () => 'token' }
  const parked = [],
    signals = []
  globalThis.fetch = async (path, options) => {
    signals.push(options.signal)
    return new Promise((_, reject) =>
      options.signal.addEventListener('abort', () => reject(options.signal.reason), { once: true }),
    )
  }
  let live = []
  const pool = createTaskStreams({
    onPark: (t) => parked.push(t),
    isFocused: (t) => t.id === 1,
    onActiveChange: (items) => (live = items),
  })
  try {
    for (const id of [1, 2, 3, 4])
      pool.start(
        id,
        'ai',
        'LEARNING:x',
        '/events?mode=LEARNING&goal=x&runId=r' + id,
        () => {},
        () => {},
        'course' + id,
      )
    assert.deepEqual(
      live.map((t) => t.id),
      [1, 3, 4],
    )
    assert.equal(parked.length, 1)
    assert.equal(parked[0].runId, 'r2')
    assert.equal(parked[0].filename, 'course2')
    assert.deepEqual(
      signals.map((s) => s.aborted),
      [false, true, false, false],
    )
  } finally {
    pool.stopAll()
  }
  await flush()
  assert.equal(live.length, 0)
})
