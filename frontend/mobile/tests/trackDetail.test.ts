import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((done, fail) => { resolve = done; reject = fail })
  return { promise, resolve, reject }
}

function harness() {
  let cursor = 0
  const slots: any[] = []
  let cleanup: (() => void) | undefined
  const requests = new Map<number, {
    equity: ReturnType<typeof deferred<any>>
    positions: ReturnType<typeof deferred<any>>
    signals: ReturnType<typeof deferred<any>>
  }>()
  const react = {
    useState(initial: unknown) {
      const index = cursor++
      if (!(index in slots)) slots[index] = initial
      return [slots[index], (value: unknown) => {
        slots[index] = typeof value === 'function'
          ? (value as (prev: unknown) => unknown)(slots[index])
          : value
      }]
    },
    useRef(initial: unknown) {
      const index = cursor++
      if (!(index in slots)) slots[index] = { current: initial }
      return slots[index]
    },
    useCallback(fn: Function) {
      cursor++
      return fn
    },
    useEffect(effect: () => void | (() => void)) {
      cleanup = effect() || undefined
    },
  }
  const jsx = (type: any, props: any) => ({ type, props })
  const exports: any = {}
  const compiled = ts.transpileModule(
    readFileSync(new URL('../src/pages/TrackPage.tsx', import.meta.url), 'utf8'),
    { compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX } },
  ).outputText
  runInNewContext(compiled, {
    exports,
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === 'antd-mobile') return { DotLoading: 'DotLoading', Popup: 'Popup', PullToRefresh: 'PullToRefresh' }
      if (name === '../api/monitor') return {
        trackApi: {
          equity(id: number) { return requests.get(id)!.equity.promise },
          positions(id: number) { return requests.get(id)!.positions.promise },
          signals(id: number) { return requests.get(id)!.signals.promise },
        },
      }
      throw new Error(`Unexpected import: ${name}`)
    },
  })
  for (const id of [1, 2]) {
    requests.set(id, { equity: deferred(), positions: deferred(), signals: deferred() })
  }
  const render = (id: number) => {
    cursor = 0
    cleanup?.()
    exports.DetailPopup({ reg: { id, strategy_ref: `strategy-${id}` }, onClose() {} })
    return cleanup
  }
  return { requests, render, slots }
}

const positions = (id: number) => ({ as_of: `2026-12-0${id}`, positions_count: 0, positions: [] })
const equity = (id: number) => ({ points: [{ value: id * 100 }] })
const signals = (id: number) => ({ signals: [{ symbol: `signal-${id}` }] })

test('late track detail response cannot overwrite the currently selected registration', async () => {
  const page = harness()
  page.render(1)
  page.render(2)

  page.requests.get(2)!.equity.resolve(equity(2))
  page.requests.get(2)!.positions.resolve(positions(2))
  page.requests.get(2)!.signals.resolve(signals(2))
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(page.slots[0]?.asOf, '2026-12-02')
  assert.equal(page.slots[0]?.signals[0]?.symbol, 'signal-2')

  page.requests.get(1)!.equity.resolve(equity(1))
  page.requests.get(1)!.positions.resolve(positions(1))
  page.requests.get(1)!.signals.resolve(signals(1))
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(page.slots[0]?.asOf, '2026-12-02')
  assert.equal(page.slots[0]?.signals[0]?.symbol, 'signal-2')
})
