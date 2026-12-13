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

// Execute the real page and LaunchCard. Only the transport/query/React seams are controlled.
function harness() {
  let cursor = 0
  const slots: any[] = []
  const effects: (() => void)[] = []
  const streams: any[] = []
  const timers = new Map<number, () => void>()
  let timerId = 0
  let refetches = 0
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
    readFileSync(new URL('../src/pages/BacktestPage.tsx', import.meta.url), 'utf8'),
    { compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX } },
  ).outputText, {
    exports, AbortController,
    setTimeout: (fn: () => void) => { timers.set(++timerId, fn); return timerId },
    clearTimeout: (id: number) => timers.delete(id),
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === '@tanstack/react-query') return {
        useQuery: ({ queryKey }: any) => ({
          data: queryKey[1] === 'strategies' ? { strategies: [{ id: 'ma', name: 'MA' }] } : { runs: [] },
          isSuccess: true, refetch: () => { refetches++ },
        }),
      }
      if (name === '../api/client') return { ApiError: HttpError }
      if (name === '../api/backtest') return {
        backtestApi: {}, backtestQK: { strategies: ['backtest', 'strategies'], runs: () => ['backtest', 'runs'] },
        strategyStreamUrl: () => '/api/backtest/strategy/stream?strategy_id=ma',
      }
      if (name === '../lib/backtestLaunch') return { DEFAULT_POLICY_INPUTS: {} }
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
      return new Proxy({}, { get: (_target, key) => String(key) })
    },
  })
  let tree: any
  function expand(n: any): any {
    if (Array.isArray(n)) return n.map(expand)
    if (!n || typeof n !== 'object') return n
    if (typeof n.type === 'function') return expand(n.type(n.props))
    return { ...n, props: { ...n.props, children: expand(n.props?.children) } }
  }
  const walk = (n: any): any[] => Array.isArray(n) ? n.flatMap(walk)
    : n && typeof n === 'object' ? [n, ...walk(n.props?.children)] : []
  const text = (n: any): string => Array.isArray(n) ? n.map(text).join('')
    : n && typeof n === 'object' ? text(n.props?.children) : n == null ? '' : String(n)
  return {
    streams, timers,
    render() { cursor = 0; tree = expand(exports.default()); effects.splice(0).forEach(fn => fn()); return this },
    text() { return text(tree) },
    nodes() { return walk(tree) },
    launch() {
      this.render().nodes().find(n => n.type === 'select').props.onChange({ target: { value: 'ma' } })
      this.render().nodes().find(n => n.type === 'button' && text(n).includes('运行回测')).props.onClick()
    },
    retry() { const [id, fn] = timers.entries().next().value ?? []; assert.ok(fn, 'scheduled retry'); timers.delete(id); fn() },
    unmount() { slots.forEach(s => s?.cleanup?.()) },
    refetches: () => refetches,
  }
}

test('actual Backtest page consumes progress/done, refreshes history and aborts terminal reading', async () => {
  const page = harness()
  page.launch()
  const stream = page.streams[0]
  assert.equal(stream.path, '/api/backtest/strategy/stream?strategy_id=ma')
  assert.equal(stream.init.headers, undefined, 'initial connection has no cursor header')
  stream.open()
  stream.emit('progress', { day: 2, total: 10, date: '2026-12-10', equity: 123456 }, '1')
  await flush()
  assert.match(page.render().text(), /2026-12-10.*2\/10/)
  stream.emit('done', { run_id: 'r1', elapsed_ms: 1200, stats: { total_return: 0.12 } }, '2')
  await flush()
  assert.match(page.render().text(), /回测完成.*1.2s/)
  assert.match(page.text(), /\+12.0%/)
  assert.equal(page.refetches(), 1)
  assert.equal(stream.signal.aborted, true)
  assert.equal(stream.cancelled, 1)
  assert.equal(stream.abortedAtReturn, true, 'abort before awaiting generator cleanup')
  assert.equal(page.timers.size, 0)
})

test('Backtest business error is terminal; malformed progress is ignored and malformed done fails honestly', async () => {
  for (const [event, data, expected] of [
    ['error', { message: '策略无数据' }, '策略无数据'],
    ['error', 'not json', '回测失败'],
    ['done', 'not json', '结果载荷解析失败'],
  ] as const) {
    const page = harness()
    page.launch()
    const stream = page.streams[0]
    stream.open()
    stream.emit('progress', 'not json')
    stream.emit(event, data)
    await flush()
    assert.ok(page.render().text().includes(expected))
    assert.equal(stream.signal.aborted, true)
    assert.equal(stream.cancelled, 1)
    assert.equal(page.timers.size, 0)
    assert.equal(page.refetches(), 0)
  }
})

test('Backtest HTTP failures remain readable and never reconnect an unauthorized stream', async () => {
  for (const status of [401, 403, 404, 500]) {
    const page = harness()
    page.launch()
    page.streams[0].fail(new HttpError(`HTTP ${status}: 无访问权限`, status))
    await flush()
    assert.ok(page.render().text().includes(`HTTP ${status}: 无访问权限`))
    assert.equal(page.streams[0].signal.aborted, true)
    assert.equal(page.timers.size, 0)
    assert.equal(page.streams.length, 1)
  }
})

test('Backtest retries interrupted streams, reports only final connection failure and bounds retries', async () => {
  const page = harness()
  page.launch()
  page.streams[0].open()
  page.streams[0].eof()
  await flush()
  assert.ok(page.render().text().includes('回测运行中'))
  assert.ok(!page.text().includes('连接失败'))
  for (let i = 1; i <= 5; i++) {
    page.retry()
    await flush()
    page.streams[i].fail()
    await flush()
    if (i < 5) assert.ok(!page.render().text().includes('连接失败'))
  }
  assert.equal(page.streams.length, 6)
  assert.equal(page.timers.size, 0)
  assert.ok(page.render().text().includes('连接失败'))
})

test('Backtest reconnect can recover to done without an intermediate false failure', async () => {
  const page = harness()
  page.launch()
  page.streams[0].open()
  page.streams[0].emit('progress', { day: 1, total: 10, date: '2026-12-10', equity: 100000 }, '5')
  await flush()
  page.streams[0].fail()
  await flush()
  assert.ok(page.render().text().includes('回测运行中'))
  assert.ok(!page.text().includes('连接断开'))
  page.retry()
  await flush()
  const recovered = page.streams[1]
  assert.equal(recovered.init.headers['Last-Event-ID'], '5')
  recovered.open()
  recovered.emit('progress', { day: 2, total: 10, date: 'duplicate', equity: 101000 }, '5')
  recovered.emit('progress', { day: 1, total: 10, date: 'stale', equity: 100000 }, '4')
  recovered.emit('progress', { day: 10, total: 10, date: '2026-12-13', equity: 110000 }, '6')
  recovered.emit('progress', { day: 1, total: 10, date: 'stale-after-new', equity: 100000 }, '5')
  await flush()
  assert.ok(page.render().text().includes('2026-12-13'), 'latest progress survives duplicate and stale IDs')
  assert.ok(!page.text().includes('stale-after-new'))
  recovered.emit('done', { run_id: 'recovered', stats: { total_return: 0.1 }, elapsed_ms: 1000 }, '7')
  recovered.emit('error', { message: 'late error must not replace done' }, '8')
  await flush()
  assert.match(page.render().text(), /回测完成/)
  assert.ok(!page.text().includes('late error'))
  assert.equal(page.refetches(), 1)
  assert.equal(recovered.signal.aborted, true)
  assert.equal(page.timers.size, 0)
})

test('Backtest consumes stale-ID done/error terminal frames after reconnect', async () => {
  for (const event of ['done', 'error'] as const) {
    const page = harness()
    page.launch()
    const first = page.streams[0]
    first.open()
    first.emit('progress', { day: 3, total: 10, date: 'before reconnect', equity: 103000 }, '10')
    await flush()
    first.fail()
    await flush()
    page.retry()
    await flush()
    const resumed = page.streams[1]
    assert.equal(resumed.init.headers['Last-Event-ID'], '10')
    resumed.open()
    resumed.emit(event, event === 'done'
      ? { run_id: 'terminal', stats: { total_return: 0.1 }, elapsed_ms: 500 }
      : { message: 'terminal error' }, '2')
    await flush()
    assert.equal(resumed.signal.aborted, true, `${event} with an old ID still terminates`)
    assert.equal(resumed.cancelled, 1)
    if (event === 'done') assert.match(page.render().text(), /回测完成/)
    else assert.ok(page.render().text().includes('terminal error'))
  }
})

test('Backtest unmount aborts reading and retry waits without further requests or visible failures', async () => {
  const page = harness()
  page.launch()
  page.unmount()
  await flush()
  assert.equal(page.streams[0].signal.aborted, true)
  assert.equal(page.timers.size, 0)
  assert.equal(page.streams.length, 1)

  const retrying = harness()
  retrying.launch()
  retrying.streams[0].fail()
  await flush()
  assert.equal(retrying.timers.size, 1)
  retrying.unmount()
  await flush()
  assert.equal(retrying.timers.size, 0)
  assert.equal(retrying.streams.length, 1)
})
