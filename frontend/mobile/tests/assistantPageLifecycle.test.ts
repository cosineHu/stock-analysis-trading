import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'

const flush = () => new Promise<void>(resolve => setImmediate(resolve))

function harness() {
  let cursor = 0
  const slots: any[] = []
  const cleanups: (() => void)[] = []
  let mounted = true
  const streams: { signal: AbortSignal }[] = []
  const react = {
    useState(initial: unknown) {
      const index = cursor++
      if (!(index in slots)) slots[index] = index === 0
        ? { configured: true, model: 'test' }
        : typeof initial === 'function' ? (initial as () => unknown)() : initial
      return [slots[index], (value: unknown) => {
        if (!mounted) throw new Error('state updated after unmount')
        slots[index] = typeof value === 'function' ? (value as (prev: unknown) => unknown)(slots[index]) : value
      }]
    },
    useRef(initial: unknown) {
      const index = cursor++
      if (!(index in slots)) slots[index] = { current: initial }
      return slots[index]
    },
    useCallback(fn: Function) { cursor++; return fn },
    useEffect(effect: () => void | (() => void)) {
      cursor++
      const cleanup = effect()
      if (cleanup) cleanups.push(cleanup)
    },
  }
  const jsx = (type: any, props: any) => ({ type, props })
  const exports: any = {}
  runInNewContext(ts.transpileModule(
    readFileSync(new URL('../src/pages/AssistantPage.tsx', import.meta.url), 'utf8'),
    { compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX } },
  ).outputText, {
    exports,
    AbortController,
    localStorage: { getItem: () => null, setItem() {} },
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === 'antd-mobile') return { Button: 'Button', TextArea: 'TextArea' }
      if (name === 'lucide-react') return { Archive: 'Archive' }
      if (name === '../api/assistant') return {
        assistantChatStream: async function* (_body: unknown, signal: AbortSignal) {
          streams.push({ signal })
          await new Promise<never>((_resolve, reject) => {
            signal.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true })
          })
          yield { type: 'done' }
        },
        assistantSessions: async () => ({ sessions: [], activeId: '' }),
        assistantStatus: async () => ({ configured: true, model: 'test' }),
        assistantSuggests: async () => [],
        decideAssistantAction: async () => ({}),
        syncAssistantSessions: async () => ({}),
      }
      if (name === '../api/auth') return { authApi: { me: async () => ({ username: 'tester' }) } }
      if (name === '../lib/assistantSessions') return { findActiveSession: () => null }
      if (name === '../lib/assistantConfirm') return {
        confirmButtons: () => [], confirmCardOf: () => null, confirmToast: () => '',
      }
      if (name === '../components/Markdown') return { default: 'Markdown' }
      if (name === '../components/SaveSnapshotDialog') return { default: 'SaveSnapshotDialog' }
      if (name === '../components/AssistantChartCard') return { AssistantChartCard: 'AssistantChartCard' }
      throw new Error(`Unexpected import: ${name}`)
    },
  })

  function nodes(node: any): any[] {
    return Array.isArray(node) ? node.flatMap(nodes)
      : node && typeof node === 'object' ? [node, ...nodes(node.props?.children)] : []
  }
  function render() {
    cursor = 0
    return nodes(exports.default())
  }
  return {
    streams,
    render,
    unmount() {
      mounted = false
      cleanups.forEach(cleanup => cleanup())
    },
  }
}

test('Assistant page aborts its stream on unmount and ignores late completion', async () => {
  const page = harness()
  await flush()
  let controls = page.render()
  const input = controls.find(node => node.type === 'TextArea')
  input.props.onChange('hello')
  controls = page.render()
  const sendButton = controls.find(node => node.type === 'Button' && node.props.children === '发送')
  assert.ok(sendButton)
  assert.equal(sendButton.props.disabled, false)
  sendButton.props.onClick()
  await flush()
  assert.equal(page.streams.length, 1)
  const signal = page.streams[0].signal
  page.unmount()
  assert.equal(signal.aborted, true)
  await flush()
})
