import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

function harness() {
  let cursor = 0
  const slots: any[] = []
  let cleanup: (() => void) | undefined
  let stateWrites = 0
  let mounted = true
  let streamStarted!: () => void
  const started = new Promise<void>(resolve => { streamStarted = resolve })
  let signal: AbortSignal | undefined

  const react = {
    useState(initial: unknown) {
      const index = cursor++
      if (!(index in slots)) slots[index] = initial
      return [slots[index], (value: unknown) => {
        if (!mounted) throw new Error('state update after unmount')
        slots[index] = typeof value === 'function' ? (value as (prev: unknown) => unknown)(slots[index]) : value
        stateWrites++
      }]
    },
    useRef(initial: unknown) {
      const index = cursor++
      if (!(index in slots)) slots[index] = { current: initial }
      return slots[index]
    },
    useEffect(effect: () => void | (() => void)) {
      cleanup = effect() || undefined
    },
  }
  const jsx = (type: any, props: any) => ({ type, props })
  const exports: any = {}
  const compiled = ts.transpileModule(
    readFileSync(new URL('../src/components/AiAnalyzeCard.tsx', import.meta.url), 'utf8'),
    { compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX } },
  ).outputText
  runInNewContext(compiled, {
    exports,
    AbortController,
    DOMException,
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === 'antd-mobile') return { SpinLoading: 'SpinLoading', TextArea: 'TextArea' }
      if (name === '../components/Markdown') return { default: 'Markdown' }
      if (name === '../api/analyze') return {
        aiAnalyzeStream: async function* (_path: string, _body: unknown, abortSignal: AbortSignal) {
          signal = abortSignal
          streamStarted()
          await new Promise<never>((_resolve, reject) => {
            abortSignal.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true })
          })
          yield { type: 'done' }
        },
      }
      if (name === '../lib/analyzeStream') return {}
      throw new Error(`Unexpected import: ${name}`)
    },
  })
  const tree = exports.AiAnalyzeCard({ path: '/analyze', body: {}, focusPlaceholder: 'focus' })
  const nodes = (node: any): any[] => Array.isArray(node) ? node.flatMap(nodes)
    : node && typeof node === 'object' ? [node, ...nodes(node.props?.children)] : []
  return {
    started,
    clickGenerate() { nodes(tree).find(node => node.type === 'button')?.props.onClick() },
    unmount() { mounted = false; cleanup?.() },
    get signal() { return signal },
    get stateWrites() { return stateWrites },
  }
}

test('AI analysis stream aborts on unmount and does not set state after cleanup', async () => {
  const page = harness()
  page.clickGenerate()
  await page.started
  const writesBeforeUnmount = page.stateWrites
  page.unmount()
  assert.equal(page.signal?.aborted, true)
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(page.stateWrites, writesBeforeUnmount)
})
