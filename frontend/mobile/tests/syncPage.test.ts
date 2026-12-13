import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

function harness() {
  let cursor = 0
  const slots: any[] = []
  const intervals: { callback: () => void; id: number }[] = []
  const cleared: number[] = []
  const calls: string[] = []
  let cleanup: (() => void) | undefined
  let intervalId = 0
  const react = {
    useState(initial: unknown) {
      const index = cursor++
      if (!(index in slots)) slots[index] = initial
      return [slots[index], (value: unknown) => { slots[index] = value }]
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
    readFileSync(new URL('../src/pages/SyncPage.tsx', import.meta.url), 'utf8'),
    { compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX } },
  ).outputText
  runInNewContext(compiled, {
    exports,
    setInterval(callback: () => void) {
      const id = ++intervalId
      intervals.push({ callback, id })
      return id
    },
    clearInterval(id: number) { cleared.push(id) },
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === 'antd-mobile') return { PullToRefresh: 'PullToRefresh', Toast: { show() {} } }
      if (name === '../api/pipeline') return {
        pipelineApi: {
          jobs: async () => {
            calls.push('jobs')
            return { active_id: 'job-7', jobs: [{ id: 7, job_name: 'post-market', status: 'RUNNING' }] }
          },
          jobDetail: async (id: string) => {
            calls.push(`job:${id}`)
            return {
              id, status: 'running', stage: 'post-market', progress: 25, stage_pct: 25,
              log: [], started_at: null, finished_at: null, duration_s: null, result: null, error: null,
            }
          },
          runPostMarket: async () => ({ job_id: 'job-8', reused: false }),
        },
      }
      if (name === '../api/stockdetail') return {
        financialSyncApi: { status: async () => ({ available: false, syncing: false, tables: {} }) },
      }
      throw new Error(`Unexpected import: ${name}`)
    },
  })
  exports.default()
  return {
    slots,
    intervals,
    cleared,
    calls,
    unmount() { cleanup?.() },
  }
}

test('Sync page resumes polling the active job on each mount and clears polling on unmount', async () => {
  const first = harness()
  await new Promise(resolve => setImmediate(resolve))
  assert.deepEqual(first.calls, ['jobs', 'job:job-7'])
  assert.equal(first.slots[2], true)
  assert.equal(first.intervals.length, 1)
  first.unmount()
  assert.deepEqual(first.cleared, [first.intervals[0].id])

  const returned = harness()
  await new Promise(resolve => setImmediate(resolve))
  assert.deepEqual(returned.calls, ['jobs', 'job:job-7'])
  assert.equal(returned.slots[2], true)
  assert.equal(returned.intervals.length, 1)
})
