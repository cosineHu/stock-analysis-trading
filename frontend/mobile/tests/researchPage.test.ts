import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

const flush = () => new Promise<void>(resolve => setImmediate(resolve))
class HttpError extends Error {
  status: number
  constructor(message: string, status: number) { super(message); this.status = status }
}

// Run the actual page handlers, state transitions and view models, not a duplicate reducer.
function harness() {
  let cursor = 0
  const slots: any[] = []
  const effects: (() => void)[] = []
  const streams: any[] = []
  const timers = new Map<number, () => void>()
  const confirmations: any[] = []
  let timerId = 0
  let invalidations = 0
  let turn = 2
  let confirmationError: Error | null = null
  const react = {
    useState(initial: any) {
      const i = cursor++
      if (!(i in slots)) slots[i] = initial
      return [slots[i], (v: any) => { slots[i] = typeof v === 'function' ? v(slots[i]) : v }]
    },
    useRef(initial: any) {
      const i = cursor++
      if (!(i in slots)) slots[i] = { current: initial }
      return slots[i]
    },
    useEffect(fn: () => any, deps: unknown[]) {
      const i = cursor++
      if (!slots[i] || deps.some((d, j) => d !== slots[i].deps[j])) {
        effects.push(() => { slots[i]?.cleanup?.(); slots[i] = { deps, cleanup: fn() } })
      }
    },
  }
  const jsx = (type: any, props: any) => ({ type, props })
  const exports: any = {}
  runInNewContext(ts.transpileModule(
    readFileSync(new URL('../src/pages/ResearchPage.tsx', import.meta.url), 'utf8'),
    { compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX } },
  ).outputText, {
    exports, AbortController, Error,
    setTimeout: (fn: () => void) => { timers.set(++timerId, fn); return timerId },
    clearTimeout: (id: number) => timers.delete(id),
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === '@tanstack/react-query') return {
        useQuery: () => ({ data: { items: [] }, refetch() {} }),
        useQueryClient: () => ({ invalidateQueries() { invalidations++ } }),
      }
      if (name === '../api/client') return { ApiError: HttpError }
      if (name === '../api/ai') return {
        aiQK: { root: ['ai'], sessions: () => ['ai', 'sessions'] },
        aiApi: {
          createSession: async () => ({ id: 's1', turn, role_id: 'neutral', key_source: 'user' }),
          continueSession: async () => ({ id: 's1', turn: ++turn, role_id: 'neutral', key_source: 'user' }),
          confirmAction: async (...args: any[]) => {
            confirmations.push(args)
            if (confirmationError) throw confirmationError
            return { id: 's1', turn: ++turn }
          },
        },
      }
      if (name === '../api/sseStream') return {
        readSseStream(path: string, init: RequestInit, options?: { onOpen?: () => void }) {
          let resolve: (v: any) => void
          let reject: (e: unknown) => void
          const queue: any[] = []
          let waiting = false
          const stream: any = {
            path, init, signal: init.signal, cancelled: 0,
            open: () => options?.onOpen?.(),
            emit(event: string, data: unknown, id?: string) {
              const item = { value: { event, data: typeof data === 'string' ? data : JSON.stringify(data), id }, done: false }
              if (waiting) { waiting = false; resolve(item) } else queue.push(item)
            },
            eof() { waiting = false; resolve({ done: true }) },
            fail(error = new Error('offline')) { waiting = false; reject(error) },
            [Symbol.asyncIterator]() { return this },
            next() {
              if (queue.length) return Promise.resolve(queue.shift())
              return new Promise((yes, no) => { resolve = yes; reject = no; waiting = true })
            },
            return() { this.cancelled++; this.abortedAtReturn = this.signal.aborted; return Promise.resolve({ done: true }) },
          }
          init.signal?.addEventListener('abort', () => { if (waiting) stream.eof() })
          streams.push(stream)
          return stream
        },
      }
      if (name === '../components/Markdown') return { default: ({ children }: any) => children }
      if (name === '../components/SaveSnapshotDialog') return { default: () => null }
      return new Proxy({}, { get: (_target, key) => String(key) })
    },
  })
  let tree: any
  function expand(n: any): any {
    if (Array.isArray(n)) return n.map(expand)
    if (!n || typeof n !== 'object') return n
    if (typeof n.type === 'function') return { ...n, rendered: expand(n.type(n.props)) }
    return { ...n, props: { ...n.props, children: expand(n.props?.children) } }
  }
  const walk = (n: any): any[] => Array.isArray(n) ? n.flatMap(walk)
    : n && typeof n === 'object' ? [n, ...walk('rendered' in n ? n.rendered : n.props?.children)] : []
  const text = (n: any): string => Array.isArray(n) ? n.map(text).join('')
    : n && typeof n === 'object' ? text('rendered' in n ? n.rendered : n.props?.children)
      : n == null ? '' : String(n)
  return {
    streams, timers, confirmations,
    setConfirmationError(error: Error | null) { confirmationError = error },
    render() { cursor = 0; tree = expand(exports.default()); effects.splice(0).forEach(fn => fn()); return this },
    nodes() { return walk(tree) },
    text() { return text(tree) },
    views() { return this.nodes().filter(n => n.type?.name === 'AssistantBlock').map(n => n.props) },
    confirm() { return this.nodes().find(n => n.type?.name === 'ConfirmBanner')?.props },
    async send() {
      this.render().nodes().find(n => n.type === 'textarea').props.onChange({ target: { value: '研究问题' } })
      this.render().nodes().find(n => n.type === 'button' && text(n).includes('发送')).props.onClick()
      await flush()
    },
    retry() { const [id, fn] = timers.entries().next().value ?? []; assert.ok(fn, 'scheduled retry'); timers.delete(id); fn() },
    unmount() { slots.forEach(s => s?.cleanup?.()) },
    invalidations: () => invalidations,
  }
}

test('Research actual page maps text/thinking/tool/HITL events, tokens and terminal cancellation', async () => {
  const page = harness()
  await page.send()
  const stream = page.streams[0]
  assert.equal(stream.path, '/api/ai/research/sessions/s1/events')
  assert.equal(stream.init.headers, undefined, 'initial connection has no cursor header')
  stream.open()
  stream.emit('text_start', {})
  stream.emit('text_delta', { delta: '回答' })
  stream.emit('thinking_delta', { delta: '推理' })
  stream.emit('tool_call', { id: 't1', name: 'run_backtest' })
  stream.emit('tool_result_delta', { id: 't1', delta: '{"status":"succeeded",' })
  stream.emit('tool_result_delta', { id: 't1', delta: '"run_id":"run1"}' })
  stream.emit('tool_result', { id: 't1', state: 'succeeded' })
  stream.emit('confirm_required', { reply_id: 'reply1', tool_calls: [{ id: 't2', name: 'trade' }] })
  stream.emit('done', { turn: 2, total_tokens: 42 })
  await flush()
  page.render()
  assert.equal(page.views().length, 1)
  const view = page.views()[0].view
  assert.equal(view.content, '回答')
  assert.equal(view.thinking, '推理')
  assert.equal(view.tools[0].result, '{"status":"succeeded","run_id":"run1"}')
  assert.equal(view.tools[0].state, 'succeeded')
  assert.equal(view.totalTokens, 42)
  assert.match(page.text(), /本轮 tokens: 42/)
  assert.match(page.text(), /回测完成/)
  assert.equal(page.confirm().calls[0].id, 't2')
  assert.equal(stream.signal.aborted, true)
  assert.equal(stream.cancelled, 1)
  assert.equal(stream.abortedAtReturn, true, 'abort before awaiting generator cleanup')
  assert.equal(page.timers.size, 0)
  assert.equal(page.invalidations(), 2)
})

test('Research resumes by numeric Last-Event-ID, preserves displayed data and drops duplicate or stale frames', async () => {
  const page = harness()
  await page.send()
  const first = page.streams[0]
  first.open()
  first.emit('text_delta', { delta: 'partial' }, '1')
  first.emit('thinking_delta', { delta: 'partial thinking' }, '2')
  first.emit('tool_call', { id: 'partial-tool', name: 'partial' }, '3')
  first.emit('text_start', {}, '4')
  await flush()
  first.eof()
  await flush()
  assert.match(page.render().text(), /连接中断，重试中/)
  page.retry()
  await flush()
  const replay = page.streams[1]
  assert.equal(replay.init.headers['Last-Event-ID'], '4')
  page.render()
  assert.equal(page.views()[0].view.content, 'partial', 'resumable reconnect does not clear visible content')
  assert.equal(page.views()[0].view.tools.length, 1)
  replay.open()
  replay.emit('text_delta', { delta: 'duplicate' }, '3')
  replay.emit('text_delta', { delta: 'old answer' }, '5')
  replay.emit('thinking_delta', { delta: 'old thinking' }, '6')
  replay.emit('tool_call', { id: 'old-tool', name: 'old tool' }, '7')
  replay.emit('confirm_required', { reply_id: 'old-reply', tool_calls: [{ id: 'old', name: 'old' }] }, '8')
  replay.emit('done', { turn: 1, total_tokens: 999 }, '9')
  replay.emit('text_delta', { delta: 'old failed turn' }, '10')
  replay.emit('error', { turn: 1, message: 'old failure' }, '11')
  replay.emit('text_delta', { delta: '完整' }, '12')
  replay.emit('text_delta', { delta: 'stale' }, '11')
  replay.emit('text_delta', { delta: '回答' }, '13')
  replay.emit('thinking_delta', { delta: '当前推理' }, '14')
  replay.emit('tool_call', { id: 'current', name: 'current tool' }, '15')
  replay.emit('tool_result_delta', { id: 'current', delta: 'result' }, '16')
  replay.emit('done', { turn: 2, total_tokens: 7 }, '17')
  await flush()
  page.render()
  assert.equal(page.views().length, 1)
  assert.equal(page.views()[0].view.content, '完整回答')
  assert.equal(page.views()[0].view.thinking, '当前推理')
  assert.equal(page.views()[0].view.tools.length, 1)
  assert.equal(page.views()[0].view.tools[0].id, 'current')
  assert.equal(page.views()[0].view.tools[0].result, 'result')
  assert.equal(page.views()[0].view.totalTokens, 7)
  assert.equal(page.confirm(), undefined)
  assert.equal(replay.signal.aborted, true)
})

test('Research consumes stale-ID done/error terminal transitions after reconnect', async () => {
  for (const event of ['done', 'error'] as const) {
    const page = harness()
    await page.send()
    const first = page.streams[0]
    first.open()
    first.emit('text_delta', { delta: 'terminal content' }, '10')
    await flush()
    first.eof()
    await flush()
    page.retry()
    await flush()
    const resumed = page.streams[1]
    assert.equal(resumed.init.headers['Last-Event-ID'], '10')
    resumed.open()
    resumed.emit(event, event === 'done'
      ? { turn: 2, total_tokens: 3 }
      : { turn: 2, message: 'terminal error' }, '2')
    await flush()
    page.render()
    assert.equal(page.views()[0].view.content, 'terminal content')
    assert.equal(page.views()[0].view.error, event === 'error' ? 'terminal error' : null)
    assert.equal(resumed.signal.aborted, true, `${event} with an old ID still terminates`)
    assert.equal(resumed.cancelled, 1)
  }
})

test('Research has five total retries even if every connection opens and emits valid replay frames', async () => {
  const page = harness()
  await page.send()
  for (let attempt = 0; attempt <= 5; attempt++) {
    const stream = page.streams[attempt]
    stream.open()
    stream.emit('text_delta', { delta: 'once' })
    stream.emit('text_start', {})
    await flush()
    stream.eof()
    await flush()
    if (attempt < 5) { page.retry(); await flush() }
  }
  page.render()
  assert.equal(page.streams.length, 6, 'initial connection plus five retries')
  assert.equal(page.timers.size, 0)
  assert.equal(page.views().length, 1)
  assert.equal(page.views()[0].view.content, 'once')
  assert.match(page.views()[0].view.error, /多次重连失败/)
  assert.equal(page.streams[5].signal.aborted, true)
  assert.equal(page.nodes().find(n => n.type === 'textarea').props.disabled, false)
})

test('Research terminal replay marker is recognized and closes the stream', async () => {
  const page = harness()
  await page.send()
  const first = page.streams[0]
  first.open()
  first.emit('text_delta', { delta: '已完成的回答' }, '1')
  await flush()
  first.eof()
  await flush()
  page.retry()
  await flush()
  const terminalReplay = page.streams[1]
  assert.equal(terminalReplay.init.headers['Last-Event-ID'], '1')
  terminalReplay.open()
  terminalReplay.emit('done', { replayed: true })
  await flush()
  page.render()
  assert.equal(page.views()[0].view.content, '已完成的回答', 'terminal replay retains resumable content')
  assert.equal(page.views()[0].view.error, null)
  assert.equal(terminalReplay.signal.aborted, true)
  assert.equal(terminalReplay.cancelled, 1)
  assert.equal(page.timers.size, 0)
})

test('Research HTTP failures never replay unauthorized streams and preserve readable errors', async () => {
  for (const status of [401, 403, 404, 500]) {
    const page = harness()
    await page.send()
    page.streams[0].fail(new HttpError(`HTTP ${status}: 无访问权限`, status))
    await flush()
    page.render()
    assert.equal(page.views()[0].view.error, `HTTP ${status}: 无访问权限`)
    assert.equal(page.streams[0].signal.aborted, true)
    assert.equal(page.streams[0].cancelled, 0, 'generator threw rather than returned a frame')
    assert.equal(page.timers.size, 0)
    assert.equal(page.streams.length, 1)
  }
})

test('Research backend error including turn zero is terminal, not a reconnect instruction', async () => {
  for (const turn of [0, 2, undefined]) {
    const page = harness()
    await page.send()
    const stream = page.streams[0]
    stream.open()
    stream.emit('text_delta', 'invalid json')
    stream.emit('text_delta', null)
    stream.emit('unknown_event', { delta: 'ignored' })
    stream.emit('text_delta', { delta: 'partial' })
    stream.emit('error', { turn, message: '生成失败' })
    await flush()
    page.render()
    assert.equal(page.views()[0].view.content, 'partial')
    assert.equal(page.views()[0].view.error, '生成失败')
    assert.equal(stream.signal.aborted, true)
    assert.equal(stream.cancelled, 1)
    assert.equal(page.timers.size, 0)
  }
})

test('Research HITL confirmation remains visible and retryable when decision request fails', async () => {
  const page = harness()
  await page.send()
  page.streams[0].emit('confirm_required', { reply_id: 'reply1', tool_calls: [{ id: 't1', name: 'trade' }] })
  await flush()
  page.setConfirmationError(new Error('网络暂不可用'))
  page.render().nodes().find(n => n.type === 'button' && n.props.children === '确认执行').props.onClick()
  await flush()
  page.render()

  assert.ok(page.confirm())
  assert.match(page.text(), /网络暂不可用/)
  assert.equal(page.confirmations.length, 1)

  page.setConfirmationError(null)
  page.render().nodes().find(n => n.type === 'button' && n.props.children === '确认执行').props.onClick()
  await flush()
  page.render()
  assert.equal(page.confirmations.length, 2)
  assert.equal(page.confirm(), undefined)
  assert.equal(page.streams.length, 2)
})

test('Research HITL decision opens a new turn without mixing replayed previous-turn content', async () => {
  const page = harness()
  await page.send()
  page.streams[0].open()
  page.streams[0].emit('text_delta', { delta: '待裁决' })
  page.streams[0].emit('confirm_required', { reply_id: 'reply1', tool_calls: [{ id: 't1', name: 'trade' }] })
  page.streams[0].emit('done', { turn: 2 })
  await flush()
  await page.render().confirm().onDecide(true)
  assert.deepEqual(page.confirmations, [['s1', 'reply1', true]])
  const next = page.streams[1]
  next.open()
  next.emit('text_delta', { delta: '待裁决' })
  next.emit('confirm_required', { reply_id: 'reply1', tool_calls: [{ id: 't1', name: 'trade' }] })
  next.emit('done', { turn: 2 })
  next.emit('text_delta', { delta: '已继续' })
  next.emit('done', { turn: 3 })
  await flush()
  page.render()
  assert.equal(page.views().length, 2)
  assert.equal(page.views()[0].view.content, '待裁决')
  assert.equal(page.views()[1].view.content, '已继续')
  assert.equal(page.confirm(), undefined)
  assert.equal(next.signal.aborted, true)
})

test('Research switching to a new session aborts the previous stream and isolates late callbacks', async () => {
  const page = harness()
  await page.send()
  const previous = page.streams[0]
  previous.open()
  previous.emit('text_delta', { delta: 'partial previous' })
  await flush()
  page.render().nodes().find(n => n.type === 'button' && n.props.children?.[1] === '新建').props.onClick()
  await flush()
  assert.equal(previous.signal.aborted, true)
  assert.equal(page.timers.size, 0)
  previous.open()
  previous.emit('done', { turn: 2, total_tokens: 999 })
  await page.send()
  const current = page.streams[1]
  current.open()
  current.emit('text_delta', { delta: 'new session answer' })
  current.emit('done', { turn: 2, total_tokens: 3 })
  await flush()
  page.render()
  assert.equal(page.views().length, 1)
  assert.equal(page.views()[0].view.content, 'new session answer')
  assert.equal(page.views()[0].view.totalTokens, 3)
  assert.ok(!page.text().includes('partial previous'))
})

test('Research unmount aborts active reading and retry waits; late onOpen cannot revive the page', async () => {
  const page = harness()
  await page.send()
  page.unmount()
  page.streams[0].open()
  page.streams[0].emit('text_delta', { delta: 'late' })
  await flush()
  assert.equal(page.streams[0].signal.aborted, true)
  assert.equal(page.streams.length, 1)
  assert.equal(page.timers.size, 0)

  const retrying = harness()
  await retrying.send()
  retrying.streams[0].fail()
  await flush()
  assert.equal(retrying.timers.size, 1)
  retrying.unmount()
  await flush()
  assert.equal(retrying.timers.size, 0)
  assert.equal(retrying.streams.length, 1)
})
