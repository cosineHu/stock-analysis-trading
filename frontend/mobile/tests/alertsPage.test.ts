import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import test from 'node:test'
import ts from 'typescript'
import * as history from '../src/lib/alertHistory.ts'

// Exercise the actual page/hook with controlled fetch-backed readable streams,
// timers and promises. No browser, network, or extra test dependency is needed.
function harness() {
  let cursor = 0
  const slots: any[] = []
  let effects: (() => void)[] = []
  let layouts: (() => void)[] = []
  const changed = (a: unknown[] | undefined, b: unknown[]) => !a || b.some((x, i) => x !== a[i])
  const effect = (queue: (() => void)[], fn: () => any, deps: unknown[]) => {
    const i = cursor++
    if (changed(slots[i]?.deps, deps)) queue.push(() => {
      slots[i]?.cleanup?.()
      slots[i] = { deps, cleanup: fn() }
    })
  }
  const react = {
    useState(initial: any) {
      const i = cursor++
      if (!(i in slots)) slots[i] = initial
      return [slots[i], (value: any) => { slots[i] = typeof value === 'function' ? value(slots[i]) : value }]
    },
    useRef(initial: any) {
      const i = cursor++
      if (!(i in slots)) slots[i] = { current: initial }
      return slots[i]
    },
    useCallback(fn: any, deps: unknown[]) {
      const i = cursor++
      if (changed(slots[i]?.deps, deps)) slots[i] = { deps, fn }
      return slots[i].fn
    },
    useEffect: (fn: () => any, deps: unknown[]) => effect(effects, fn, deps),
    useLayoutEffect: (fn: () => any, deps: unknown[]) => effect(layouts, fn, deps),
  }
  const requests: { params: any; resolve: (body: any) => void; reject: (e: Error) => void }[] = []
  const ruleRequests: { resolve: (body: any) => void; reject: (e: Error) => void }[] = []
  const listeners = new Map<string, () => void>()
  const document = {
    visibilityState: 'visible',
    addEventListener: (name: string, fn: () => void) => listeners.set(name, fn),
    removeEventListener: (name: string) => listeners.delete(name),
  }
  const timers = new Map<number, { fn: () => void; delay: number }>()
  let timerId = 0
  type Frame = { event: string; data: string }
  const streams: {
    path: string; init?: RequestInit
    controller: { enqueue: (frame: Frame) => void; error: (error: Error) => void; close: () => void }
    cancelled: number; readonly released: boolean; open: () => void
  }[] = []
  // Exercise the real parser too. Only its raw fetch seam is replaced; paths
  // stay paths here (native URL resolution/auth belongs to transport tests).
  const rawStreamingFetch = (path: string, init?: RequestInit) => new Promise<Response>((resolve, reject) => {
    let opened = false
    let wire!: ReadableStreamDefaultController<Uint8Array>
    const body = new ReadableStream<Uint8Array>({
      start(controller) { wire = controller },
      cancel() { stream.cancelled++ },
    })
    const response = new Response(body, { headers: { 'Content-Type': 'text/event-stream' } })
    const abort = () => {
      reject(init?.signal?.reason)
      void body.cancel().catch(() => {})
    }
    const stream = {
      path, init, cancelled: 0,
      get released() { return !body.locked },
      open() {
        if (opened || init?.signal?.aborted) return
        opened = true
        init?.signal?.removeEventListener('abort', abort)
        resolve(response)
      },
      controller: {
        enqueue(frame: Frame) {
          wire.enqueue(new TextEncoder().encode(`event: ${frame.event}\ndata: ${frame.data}\n\n`))
        },
        error(error: Error) {
          if (opened) wire.error(error)
          else {
            init?.signal?.removeEventListener('abort', abort)
            reject(error)
            void body.cancel().catch(() => {})
          }
        },
        close() { wire.close() },
      },
    }
    streams.push(stream)
    init?.signal?.addEventListener('abort', abort, { once: true })
  })
  const parser: any = {}
  const parserSource = readFileSync(new URL('../src/api/sseStream.ts', import.meta.url), 'utf8')
  runInNewContext(ts.transpileModule(parserSource, {
    compilerOptions: { module: ts.ModuleKind.CommonJS },
  }).outputText, {
    exports: parser, TextDecoder, DOMException,
    require(name: string) {
      assert.equal(name, './client.ts')
      return {
        rawStreamingFetch,
        // The transport double owns no auth epochs. Still provide the complete
        // parser-facing interface: omitting this guard closes the reader before
        // onOpen and disguises a harness error as a connection failure.
        assertStreamingResponseCurrent(response: Response) { assert.ok(response instanceof Response) },
        ApiError: class extends Error {},
      }
    },
  })
  const push = (i: number, event: string, data: unknown) => {
    streams[i].open()
    streams[i].controller.enqueue({ event, data: JSON.stringify(data) })
  }
  const jsx = (type: any, props: any) => ({ type, props })
  const exports: any = {}
  const source = readFileSync(new URL('../src/pages/AlertsPage.tsx', import.meta.url), 'utf8')
  const compiled = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX },
  }).outputText
  runInNewContext(compiled, {
    exports,
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === 'antd-mobile') return { Tabs: { Tab: 'Tab' }, Toast: { clear() {}, show() {} } }
      if (name === '../lib/alertHistory') return history
      if (name === '../api/sseStream') return parser
      if (name === '../api/monitor') return {
        ALERT_STREAM_PATH: '/api/intraday/stream', ALERT_SSE_EVENT: 'strategy_alert',
        monitorApi: {
          listAlerts: (params: any) => new Promise((resolve, reject) => requests.push({ params, resolve, reject })),
          listRules: () => new Promise((resolve, reject) => ruleRequests.push({ resolve, reject })),
          saveRule: async () => ({}), deleteRule: async () => ({}),
        },
      }
      return {}
    },
    AbortController,
    document,
    setTimeout: (fn: () => void, delay: number) => { timers.set(++timerId, { fn, delay }); return timerId },
    clearTimeout: (id: number) => timers.delete(id),
  })
  function find(node: any): any {
    if (!node) return undefined
    if (node.type?.name === 'HistoryTab') return node.props
    const children = node.props?.children
    for (const child of Array.isArray(children) ? children : [children]) {
      const found = find(child)
      if (found) return found
    }
  }
  return {
    requests, ruleRequests, streams, timers, push, listeners,
    unmount() { slots.forEach(slot => slot?.cleanup?.()) },
    foreground() {
      document.visibilityState = 'hidden'
      listeners.get('visibilitychange')?.()
      document.visibilityState = 'visible'
      listeners.get('visibilitychange')?.()
    },
    runTimer(id: number) { const timer = timers.get(id); timers.delete(id); timer?.fn() },
    render() {
      cursor = 0
      effects = []
      layouts = []
      const view = find(exports.default())
      layouts.forEach(fn => fn())
      effects.forEach(fn => fn())
      return view
    },
    renderRules() {
      cursor = 0
      effects = []
      layouts = []
      const tree = exports.RulesTab()
      const walk = (node: any): any[] => Array.isArray(node) ? node.flatMap(walk)
        : node && typeof node === 'object' ? [node, ...walk(node.props?.children)] : []
      const root = { type: 'root', props: { children: tree } }
      layouts.forEach(fn => fn())
      effects.forEach(fn => fn())
      return { tree, nodes: walk(root) }
    },
  }
}
const alert = (ts: number) => ({ ts, source: 'monitor', type: 'price', message: `alert-${ts}` })
const flush = async () => { await Promise.resolve(); await Promise.resolve(); await new Promise(resolve => setImmediate(resolve)) }

test('older rule-list response cannot overwrite a newer refresh result', async () => {
  const page = harness()
  let view = page.renderRules()
  assert.equal(page.ruleRequests.length, 1)
  const pull = view.nodes.find(node => typeof node.props?.onRefresh === 'function')
  assert.ok(pull)
  void pull.props.onRefresh()
  assert.equal(page.ruleRequests.length, 2)

  page.ruleRequests[1].resolve({ rules: [{ id: 2, name: 'new-rule', type: 'price', enabled: true, scope: 'all', severity: 'info' }] })
  await flush()
  view = page.renderRules()
  page.ruleRequests[0].resolve({ rules: [{ id: 1, name: 'old-rule', type: 'price', enabled: true, scope: 'all', severity: 'info' }] })
  await flush()
  view = page.renderRules()
  const viewText = (node: any): string => Array.isArray(node) ? node.map(viewText).join('')
    : node && typeof node === 'object' ? viewText(node.props?.children)
      : node == null || typeof node === 'boolean' ? '' : String(node)
  assert.match(viewText(view.tree), /new-rule/)
  assert.doesNotMatch(viewText(view.tree), /old-rule/)
})

test('pending history cannot erase live rows; duplicate and delayed SSE stay unique and sorted', async () => {
  const page = harness()
  page.render()
  await flush()
  assert.equal(page.streams[0].path, '/api/intraday/stream')
  page.push(0, 'strategy_alert', { alerts: [alert(300), alert(300)] })
  await flush()
  page.requests[0].resolve({ alerts: [alert(200)], total: 1 })
  await flush()
  page.push(0, 'strategy_alert', { alerts: [alert(100), alert(200), alert(400)] })
  await flush()
  const view = page.render()
  assert.deepEqual(Array.from(view.alerts, (a: any) => a.ts), [400, 300, 200, 100])
})

test('live batches preserve current extension projections on existing history rows', async () => {
  const page = harness()
  page.render().onExtColumnsChange('current.field')
  page.render()
  await flush()
  page.requests[1].resolve({ alerts: [{ ...alert(200), current__field: 7 }], total: 1 })
  await flush()
  page.push(0, 'strategy_alert', { alerts: [alert(300)] })
  await flush()
  const view = page.render()
  assert.equal(view.alerts[1].current__field, 7)
})

test('stream errors actively abort, retry with exponential delay, and recovery fetches history once', async () => {
  const page = harness()
  page.render()
  await flush()
  assert.equal(page.streams.length, 1)
  page.streams[0].open()
  await flush()
  page.streams[0].controller.error(new Error('network down'))
  await flush()
  assert.equal(page.streams[0].init?.signal?.aborted, true)
  assert.deepEqual(Array.from(page.timers.values(), timer => timer.delay), [2_000])
  page.runTimer([...page.timers.keys()][0])
  await flush()
  assert.equal(page.streams.length, 2)
  page.streams[1].open() // Idle HTTP success must catch up without any SSE data.
  await flush()
  assert.equal(page.render().streamStatus, 'connected')
  assert.equal(page.requests.length, 2) // initial fetch + recovery catch-up
  page.push(1, 'heartbeat', {})
  page.push(1, 'strategy_alert', { alerts: [] })
  await flush()
  assert.equal(page.requests.length, 2)
})

test('foreground recovery cancels pending backoff and reconnects immediately', async () => {
  const page = harness()
  page.render()
  await flush()
  page.streams[0].controller.error(new Error('network down'))
  await flush()
  assert.equal(page.timers.size, 1)
  page.foreground()
  await flush()
  assert.equal(page.timers.size, 0)
  assert.equal(page.streams.length, 2)
  page.push(1, 'strategy_alert', { alerts: [] })
  await flush()
  assert.equal(page.requests.length, 2)
})

test('foreground replaces a silently stuck reader; old completion cannot schedule another retry', async () => {
  const page = harness()
  page.render()
  await flush()
  page.streams[0].open()
  assert.equal(page.requests.length, 1)
  page.foreground()
  await flush()
  assert.equal(page.streams.length, 2)
  assert.equal(page.streams[0].init?.signal?.aborted, true)
  assert.equal(page.streams[0].cancelled, 1)
  assert.equal(page.streams[0].released, true)
  assert.equal(page.timers.size, 0)
  page.streams[1].open()
  await flush()
  assert.equal(page.requests.length, 2)
  page.push(1, 'strategy_alert', { alerts: [alert(200)] })
  await flush()
  assert.equal(page.requests.length, 2)
  assert.equal(page.render().alerts[0].ts, 200)
  page.unmount()
})

test('normal EOF schedules a delayed retry and successful handshake resets backoff', async () => {
  const page = harness()
  page.render()
  await flush()
  page.streams[0].controller.error(new Error('handshake failed'))
  await flush()
  page.runTimer([...page.timers.keys()][0])
  await flush()
  page.streams[1].open()
  page.streams[1].controller.close()
  await flush()
  assert.equal(page.streams[1].init?.signal?.aborted, true)
  assert.equal(page.streams[1].released, true)
  assert.equal(page.streams.length, 2)
  assert.deepEqual(Array.from(page.timers.values(), timer => timer.delay), [2_000])
  assert.equal(page.render().streamStatus, 'reconnecting')
  page.unmount()
})

test('only strategy_alert frames with a valid alerts array can add live rows', async () => {
  const page = harness()
  page.render()
  await flush()
  page.push(0, 'quote', { alerts: [alert(100)] })
  page.streams[0].controller.enqueue({ event: 'strategy_alert', data: '{invalid' })
  page.streams[0].controller.enqueue({ event: 'strategy_alert', data: 'null' })
  page.push(0, 'strategy_alert', { alerts: 'bad shape' })
  page.push(0, 'strategy_alert', { alerts: [alert(200)] })
  await flush()
  assert.deepEqual(Array.from(page.render().alerts, (a: any) => a.ts), [200])
  assert.equal(page.timers.size, 0)
  page.unmount()
})

test('retry delay doubles and caps at 60 seconds', async () => {
  const page = harness()
  page.render()
  await flush()
  for (const expected of [2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000]) {
    const i = page.streams.length - 1
    page.streams[i].controller.error(new Error('network down'))
    await flush()
    assert.equal([...page.timers.values()][0]?.delay, expected)
    page.runTimer([...page.timers.keys()][0])
    await flush()
  }
})

test('unmount aborts pending reader and clears visibility listener without reconnecting', async () => {
  const page = harness()
  page.render()
  await flush()
  page.streams[0].open()
  await flush()
  page.unmount()
  await flush()
  assert.equal(page.streams[0].init?.signal?.aborted, true)
  assert.equal(page.streams[0].cancelled, 1)
  assert.equal(page.streams[0].released, true)
  assert.equal(page.listeners.size, 0)
  assert.equal(page.timers.size, 0)
  page.foreground()
  page.streams[0].open() // Delayed handshake cannot update a disposed page.
  assert.equal(page.requests.length, 1)
  assert.equal(page.streams.length, 1)
})

test('unmount removes pending backoff so no new stream is created', async () => {
  const page = harness()
  page.render()
  await flush()
  page.streams[0].controller.error(new Error('network down'))
  await flush()
  const timerId = [...page.timers.keys()][0]
  assert.equal(page.timers.size, 1)
  page.unmount()
  assert.equal(page.timers.size, 0)
  page.runTimer(timerId)
  assert.equal(page.streams.length, 1)
})

test('older filter success cannot overwrite newest rows, total or loading', async () => {
  const page = harness()
  let view = page.render()
  view.onExtColumnsChange('new.field')
  page.render()
  page.requests[0].resolve({ alerts: [{ ...alert(100), old__field: 1 }], total: 99 })
  await flush()
  view = page.render()
  assert.equal(view.alerts.length, 0)
  assert.equal(view.total, null)
  assert.equal(view.loading, true)
  page.requests[1].resolve({ alerts: [{ ...alert(200), new__field: 2 }], total: 2 })
  await flush()
  view = page.render()
  assert.equal(view.alerts[0].ts, 200)
  assert.equal(view.total, 2)
  assert.equal(view.loading, false)
})

test('older filter failure cannot replace newest success with an error', async () => {
  const page = harness()
  page.render().onExtColumnsChange('new.field')
  page.render()
  page.requests[1].resolve({ alerts: [alert(200)], total: 2 })
  await flush()
  page.requests[0].reject(new Error('old filter failed'))
  await flush()
  const view = page.render()
  assert.equal(view.error, null)
  assert.equal(view.loading, false)
  assert.equal(view.alerts[0].ts, 200)
})
