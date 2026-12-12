import { test } from 'node:test'
import assert from 'node:assert/strict'
import { consumeTaskStream } from '../../../extension/lib/sseParser.js'

import { readFileSync } from 'node:fs'
test('shared task protocol handles UTF-8, heartbeat, CRLF and every byte boundary', async () => {
  const fixture = JSON.parse(
    readFileSync(new URL('../../../test-fixtures/task-events.json', import.meta.url), 'utf8'),
  )
  const bytes = new TextEncoder().encode(
    ': keep-alive\r\n\r\n' + fixture.map((e) => 'data: ' + JSON.stringify(e) + '\r\n\r\n').join(''),
  )
  for (let i = 1; i < bytes.length; i++) {
    const stream = new ReadableStream({
      start(c) {
        c.enqueue(bytes.slice(0, i))
        c.enqueue(bytes.slice(i))
        c.close()
      },
    })
    const events = []
    assert.equal(
      await consumeTaskStream(stream, (e) => events.push(e), new AbortController().signal),
      true,
    )
    assert.deepEqual(events, fixture)
  }
})
