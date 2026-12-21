import assert from 'node:assert/strict'
import test from 'node:test'
import { reconnectDelay, waitForRetry } from '../lib/sseRetry.js'

test('reconnections spread out, respect delay seconds and HTTP dates and cap bad values', () => {
  const now = Date.UTC(2026, 0, 1)
  const delay = (n, hint) => reconnectDelay(n, hint, now, () => 0)
  assert.deepEqual(
    [0, 1, 2, 3, 4, 999].map((n) => delay(n)),
    [1000, 2000, 4000, 8000, 15000, 15000],
  )
  assert.equal(delay(0, '15'), 15000)
  assert.equal(delay(1, new Date(now + 10000).toUTCString()), 10000)
  for (const invalid of ['-7', 'invalid GMT', '1.3', '', new Date(now - 5000).toUTCString()])
    assert.equal(delay(2, invalid), 4000)
  assert.equal(delay(1, '99999999'), 120000)
  assert.equal(
    reconnectDelay(1, null, now, () => 0.5),
    2250,
  )
})

test('closing or changing account interrupts a delayed reconnect', async () => {
  const controller = new AbortController()
  const done = waitForRetry(120000, controller.signal)
  controller.abort()
  await done
  await waitForRetry(120000, controller.signal)
})

test('an offline stream only wakes on connectivity or cancellation', async (t) => {
  const events = new EventTarget()
  const descriptors = ['navigator', 'addEventListener', 'removeEventListener'].map((k) => [
    k,
    Object.getOwnPropertyDescriptor(globalThis, k),
  ])
  t.after(() => {
    for (const [k, v] of descriptors)
      if (v) Object.defineProperty(globalThis, k, v)
      else delete globalThis[k]
  })
  Object.defineProperty(globalThis, 'navigator', { value: { onLine: false }, configurable: true })
  globalThis.addEventListener = events.addEventListener.bind(events)
  globalThis.removeEventListener = events.removeEventListener.bind(events)
  const controller = new AbortController()
  let resolved = false
  const done = waitForRetry(1, controller.signal).then(() => {
    resolved = true
  })
  await new Promise((resolve) => setTimeout(resolve, 15))
  assert.equal(resolved, false)
  events.dispatchEvent(new Event('online'))
  await done
  assert.equal(resolved, true)
})
