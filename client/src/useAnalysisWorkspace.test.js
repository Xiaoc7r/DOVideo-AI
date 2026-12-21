import assert from 'node:assert/strict'
import test, { beforeEach } from 'node:test'
import { useAnalysisWorkspace } from './useAnalysisWorkspace.js'
import { clearAuthToken, setAuthToken } from './api.js'

const item = { id: 7, filename: 'sample.mp4' }
const json = (data) => Response.json({ code: 0, message: 'success', data })
const deferred = () => {
  let resolve
  const promise = new Promise((done) => {
    resolve = done
  })
  return { promise, resolve }
}

beforeEach(() => {
  const storage = new Map()
  globalThis.localStorage = {
    getItem: (key) => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: (key) => storage.delete(key),
  }
  setAuthToken('token')
})

function setup() {
  const starts = []
  const workspace = useAnalysisWorkspace({
    demoMode: false,
    taskStreams: { has: () => false, start: (...args) => starts.push(args), stopMedia() {} },
    showMessage() {},
    findMediaItem: () => item,
  })
  return { ...workspace, starts }
}

test('late history cannot replace a new submission and old metadata is cleared', async () => {
  const history = deferred()
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/analysis-status')) return history.promise
    if (url.startsWith('/media/playback')) return json('https://example.com/video.mp4')
    return json(null)
  }
  const workspace = setup()
  const opening = workspace.openAgent(item)
  workspace.sidebar.value.plan = { tasks: ['old plan'] }
  workspace.sidebar.value.evaluation = { criticPassed: true }
  workspace.sidebar.value.feedback = 1
  await workspace.submitAgent()
  history.resolve(json({ state: 'COMPLETED', result: 'old result' }))
  await opening
  assert.equal(workspace.sidebar.value.mode, 'result')
  assert.equal(workspace.sidebar.value.content, '')
  assert.equal(workspace.sidebar.value.evaluation, null)
  assert.equal(workspace.sidebar.value.feedback, null)
  assert.equal(workspace.sidebar.value.plan, null)
  assert.equal(workspace.starts.length, 1)
})

test('logout during submission cannot restart task streams', async () => {
  const submission = deferred()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/ai?') ? submission.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  const submitting = workspace.submitAgent()
  clearAuthToken()
  workspace.resetWorkspace()
  submission.resolve(json(null))
  await submitting
  assert.equal(workspace.starts.length, 0)
  assert.equal(workspace.sidebar.value.mediaId, null)
})

test('terminal stream errors return the analysis panel to a visible retry state', async () => {
  globalThis.fetch = async () => json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  await workspace.submitAgent()
  const onError = workspace.starts[0][5]
  onError(new Error('没有权限读取任务'), 1, true)
  assert.equal(workspace.sidebar.value.loading, false)
  assert.equal(workspace.sidebar.value.mode, 'compose')
  assert.equal(workspace.sidebar.value.error, '没有权限读取任务')
})

test('closing an evidence search releases its busy state and discards the late result', async () => {
  const evidence = deferred()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/evidence-search') ? evidence.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'queue'
  const searching = workspace.searchEvidence()
  workspace.closeSidebar()
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
  evidence.resolve(json([{ snippet: 'late result' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
})

test('revising the same media invalidates its previous evidence search and releases busy state', async () => {
  const evidence = deferred()
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/evidence-search')) return evidence.promise
    if (url.startsWith('/analysis/analysis-status'))
      return json({ state: 'COMPLETED', result: 'old report' })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'old evidence'
  const searching = workspace.searchEvidence()
  workspace.sidebar.value.planDraft = ['new task']
  await workspace.rerunWithPlan()
  assert.equal(workspace.sidebar.value.evidenceLoading, false)
  evidence.resolve(json([{ snippet: 'old evidence' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [])
  assert.equal(workspace.sidebar.value.evidenceError, '')
})

test('an auth session change discards old evidence even without a workspace reset', async () => {
  const evidence = deferred()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/evidence-search') ? evidence.promise : json({ state: 'NOT_STARTED' })
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.evidenceQuery = 'old user evidence'
  const searching = workspace.searchEvidence()
  setAuthToken('new-session')
  workspace.sidebar.value.evidenceResults = [{ snippet: 'new session result' }]
  evidence.resolve(json([{ snippet: 'old session result' }]))
  await searching
  assert.deepEqual(workspace.sidebar.value.evidenceResults, [{ snippet: 'new session result' }])
})

test('switching panels while transcription is submitted keeps its background stream', async () => {
  const submission = deferred()
  let submitted
  const started = new Promise((resolve) => {
    submitted = resolve
  })
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/transcribe?')) {
      submitted()
      return submission.promise
    }
    return json({ state: 'NOT_STARTED' })
  }
  const workspace = setup()
  const transcribing = workspace.transcribe(item.id)
  await started
  await workspace.openAgent({ id: 8, filename: 'another.mp4' })
  submission.resolve(json(null))
  await transcribing
  assert.equal(workspace.sidebar.value.mediaId, 8)
  assert.equal(workspace.starts.length, 1)
  assert.equal(workspace.starts[0][0], 7)
  assert.equal(workspace.starts[0][1], 'text')
})

test('a late follow-up from the previous plan cannot append to a revision of the same goal', async () => {
  const answer = deferred()
  globalThis.fetch = async (url) => {
    if (url.startsWith('/analysis/follow-up')) return answer.promise
    if (url.startsWith('/analysis/analysis-status'))
      return json({ state: 'COMPLETED', result: 'old report' })
    return json(null)
  }
  const workspace = setup()
  await workspace.openAgent(item)
  workspace.sidebar.value.followUp = 'old plan question'
  const asking = workspace.submitFollowUp()
  workspace.sidebar.value.planDraft = ['new task']
  await workspace.rerunWithPlan()
  answer.resolve(json('late old answer'))
  await asking
  assert.equal(workspace.sidebar.value.content, 'old report')
  assert.equal(workspace.sidebar.value.loading, true)
  assert.equal(workspace.sidebar.value.followUpLoading, false)
  assert.equal(workspace.sidebar.value.rerunLoading, false)
})

test('editing the evidence query invalidates a pending result', async () => {
  const pending = deferred()
  globalThis.fetch = () => pending.promise
  const w = setup()
  w.sidebar.value.mediaId = 7
  w.sidebar.value.evidenceQuery = '甲'
  const request = w.searchEvidence()
  w.sidebar.value.evidenceQuery = '乙'
  pending.resolve(json([{ snippet: '甲' }]))
  await request
  assert.deepEqual(w.sidebar.value.evidenceResults, [])
  assert.equal(w.sidebar.value.evidenceLoading, false)
})
test('follow-up uses JSON and preserves a newer draft', async () => {
  const pending = deferred()
  globalThis.fetch = (url, options) => {
    assert.equal(url, '/analysis/follow-up')
    assert.equal(JSON.parse(options.body).question, '第一问')
    return pending.promise
  }
  const w = setup()
  Object.assign(w.sidebar.value, {
    type: 'ai',
    mediaId: 7,
    mode: 'result',
    visible: true,
    goal: '目标',
    analysisMode: 'GENERAL',
    followUp: '第一问',
  })
  const request = w.submitFollowUp()
  w.sidebar.value.followUp = '第二问'
  pending.resolve(json('第一答'))
  await request
  assert.equal(w.sidebar.value.followUp, '第二问')
  assert.match(w.sidebar.value.content, /第一答/)
})

test('undoing a draft edit does not re-enable a late history response', async () => {
  const history = deferred()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/analysis-status') ? history.promise : json(null)
  const w = setup()
  const opening = w.openAgent(item)
  const panel = w.sidebar.value
  const before = panel.goal
  panel.goal = 'another question'
  panel.goal = before
  history.resolve(json({ state: 'COMPLETED', result: 'stale' }))
  await opening
  assert.equal(panel.mode, 'compose')
  assert.equal(panel.content, '')
})

test('cancel a new goal restores the same report without submitting or reviving old requests', async () => {
  const question = deferred()
  globalThis.fetch = () => question.promise
  const w = setup()
  const panel = w.sidebar.value
  Object.assign(panel, {
    visible: true,
    mediaId: 7,
    mode: 'result',
    content: 'my report',
    goal: 'goal',
    analysisMode: 'LEARNING',
    followUp: 'question',
  })
  const pending = w.submitFollowUp()
  assert.equal(panel.followUpLoading, true)
  w.startNewAnalysis()
  assert.equal(panel.followUpLoading, false)
  panel.goal = 'different'
  panel.analysisMode = 'GENERAL'
  w.cancelNewAnalysis()
  question.resolve(json('late answer'))
  await pending
  assert.equal(panel.content, 'my report')
  assert.equal(panel.mode, 'result')
  assert.equal(panel.goal, 'goal')
  assert.equal(panel.analysisMode, 'LEARNING')
  assert.equal(panel.previousReport, null)
  assert.equal(w.starts.length, 0)
})

test('demo never reads or replaces private drafts and leaves no agent data on text view', async (t) => {
  const w = useAnalysisWorkspace({
    demoMode: true,
    findMediaItem: () => ({ ...item, transcriptText: '文字' }),
    taskStreams: { has: () => false },
    showMessage() {},
  })
  const read = t.mock.method(localStorage, 'getItem', (key) =>
    key === 'authToken' ? 'token' : 'private',
  )
  const write = t.mock.method(localStorage, 'setItem')
  const network = t.mock.method(globalThis, 'fetch', () => {
    throw new Error('demo should stay offline')
  })
  await w.openAgent(item)
  w.showDemoResult()
  assert.notEqual(w.sidebar.value.goal, 'private')
  assert.match(w.sidebar.value.playbackUrl, /webm/)
  w.closeSidebar()
  await w.transcribe(item.id)
  assert.equal(w.sidebar.value.content, '文字')
  assert.equal(w.sidebar.value.type, 'text')
  assert.ok(!w.sidebar.value.playbackUrl && !w.sidebar.value.plan)
  assert.equal(
    read.mock.calls.some((c) => c.arguments[0] !== 'authToken'),
    false,
  )
  assert.equal(write.mock.callCount(), 0)
  assert.equal(network.mock.callCount(), 0)
})

for (const action of ['switch', 'reopen', 'delete', 'logout', 'removeOther']) {
  test('pending auto classification: ' + action, async () => {
    const classification = deferred()
    const submissions = []
    let routeSignal
    globalThis.fetch = async (url, options) => {
      if (url === '/analysis/route') {
        routeSignal = options.signal
        return classification.promise
      }
      if (url.startsWith('/analysis/ai?')) {
        submissions.push(new URL(url, 'http://localhost').searchParams)
        return new Response('ok', { headers: { 'X-Analysis-Run': 'first-run' } })
      }
      if (url.startsWith('/analysis/analysis-status')) return json({ state: 'NOT_STARTED' })
      return json(null)
    }
    const w = setup()
    await w.openAgent(item)
    w.sidebar.value.goal = 'A'
    w.sidebar.value.analysisMode = 'AUTO'
    const done = w.submitAgent()
    assert.equal(w.pendingTasks.value.length, 1)
    w.closeSidebar()
    await w.openAgent({ id: 8, filename: 'second.mp4' })
    w.sidebar.value.goal = 'B'
    if (action === 'reopen') {
      await w.openAgent(item)
      assert.equal(w.sidebar.value.loading, true)
      await w.submitAgent()
    }
    if (action === 'delete') w.discardMediaWorkspace(item.id)
    if (action === 'removeOther') w.discardMediaWorkspace(8)
    if (action === 'logout') {
      clearAuthToken()
      w.resetWorkspace()
    }
    classification.resolve(json({ mode: 'LEARNING' }))
    await done
    assert.equal(w.pendingTasks.value.length, 0)
    if (action === 'delete' || action === 'logout') {
      assert.equal(routeSignal.aborted, true)
      assert.equal(submissions.length, 0)
      assert.equal(w.starts.length, 0)
      return
    }
    assert.equal(submissions.length, 1)
    assert.deepEqual(Object.fromEntries(submissions[0]), { id: '7', goal: 'A', mode: 'LEARNING' })
    assert.equal(w.starts.length, 1)
    assert.match(w.starts[0][3], /runId=first-run/)
    await w.starts[0][4]({ state: 'COMPLETED', result: 'A report' })
    if (action === 'switch') {
      assert.equal(w.sidebar.value.goal, 'B')
      assert.equal(w.sidebar.value.content, '')
    }
    if (action === 'reopen') {
      assert.equal(w.sidebar.value.content, 'A report')
      assert.equal(w.sidebar.value.analysisMode, 'LEARNING')
    }
  })
}
test('deleting during transcription preflight prevents late submission', async () => {
  const pending = deferred()
  let calls = 0
  globalThis.fetch = async () => {
    calls++
    return pending.promise
  }
  const w = setup()
  const done = w.transcribe(item.id)
  w.discardMediaWorkspace(item.id)
  pending.resolve(json({ state: 'NOT_STARTED' }))
  await done
  assert.equal(calls, 1)
  assert.equal(w.starts.length, 0)
  assert.equal(w.pendingTasks.value.length, 0)
})

test('restoring a different goal follows its run without overwriting the current draft', async () => {
  const w = setup()
  const requests = []
  globalThis.fetch = async (url, opts) => {
    requests.push([url, opts.method])
    if (url.startsWith('/analysis/analysis-status'))
      return json({ state: 'QUEUED', runId: 'source' })
    return json(null)
  }
  await w.openAgent(item)
  w.sidebar.value.goal = 'Unfinished draft'
  w.sidebar.value.analysisMode = 'REVIEW'
  w.closeSidebar()
  await w.openAgent(item, { goal: 'Original: aim', mode: 'LEARNING', runId: 'source' })
  assert.equal(w.sidebar.value.goal, 'Original: aim')
  assert.equal(w.sidebar.value.analysisMode, 'LEARNING')
  assert.match(w.starts.at(-1)[3], /runId=source/)
  w.closeSidebar()
  await w.openAgent(item)
  assert.equal(w.sidebar.value.goal, 'Unfinished draft')
  assert.equal(w.sidebar.value.analysisMode, 'REVIEW')
  assert.ok(requests.every(([, method]) => !method || method === 'GET'))
})

test('an old run never displays a newer result under the same goal', async () => {
  const w = setup()
  globalThis.fetch = async (url) =>
    url.startsWith('/analysis/analysis-status')
      ? json({ runId: 'changed', state: 'COMPLETED', result: 'must stay separate' })
      : json(null)
  await w.openAgent(item, { goal: 'Original', mode: 'LEARNING', runId: 'old' })
  assert.match(w.sidebar.value.error, /已有更新/)
  assert.doesNotMatch(w.sidebar.value.content || '', /must stay separate/)
  assert.equal(w.starts.length, 0)
})

test('viewing a failed transcription shows the partial result without submitting it again', async () => {
  let requests = 0
  globalThis.fetch = async (url, opts) => {
    requests++
    assert.equal(opts.method, undefined)
    return json({ state: 'FAILED', message: 'incomplete', result: 'partial transcript' })
  }
  const w = setup()
  await w.transcribe(item.id, item)
  assert.equal(w.sidebar.value.error, 'incomplete')
  assert.equal(w.sidebar.value.content, 'partial transcript')
  assert.equal(w.sidebar.value.loading, false)
  assert.equal(requests, 1)
  assert.equal(w.starts.length, 0)
})
