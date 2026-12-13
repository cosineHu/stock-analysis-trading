import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import test from 'node:test'
import ts from 'typescript'

// 执行实际页面的事件处理与 JSX，React/API/元素聚焦边界可控；不依赖浏览器或计时器。
function harness() {
  let cursor = 0
  const slots: any[] = []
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
    useMemo(fn: () => any) { cursor++; return fn() },
  }
  const presets = [1, 2].map(n => ({
    id: `preset-${n}`, name: `策略${n}`, description: '', tags: [], asset_types: ['stock', 'etf'],
  }))
  const requests: { kind: string; args: any[]; resolve: (body: any) => void; reject: (error: Error) => void }[] = []
  const request = (kind: string, args: any[]) => new Promise((resolve, reject) => {
    requests.push({ kind, args, resolve, reject })
  })
  const toasts: any[] = []
  const invalidations: any[] = []
  const focused: string[] = []
  const scrolled: string[] = []
  const jsx = (type: any, props: any) => ({ type, props })
  class ApiError extends Error {}
  const exports: any = {}
  const source = readFileSync(new URL('../src/pages/ScreenerPage.tsx', import.meta.url), 'utf8')
  const compiled = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX },
  }).outputText
  runInNewContext(compiled, {
    exports,
    Error,
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === '@tanstack/react-query') return {
        useQuery: () => ({ data: { presets }, isSuccess: true }),
        useQueryClient: () => ({ invalidateQueries: (opts: any) => { invalidations.push(opts); return Promise.resolve() } }),
      }
      if (name === 'antd-mobile') return {
        Button: 'Button', PullToRefresh: 'PullToRefresh', SpinLoading: 'SpinLoading',
        Toast: { show: (opts: any) => toasts.push(opts) },
      }
      if (name === '../api/client') return { ApiError }
      if (name === '../api/extdata') return {
        evaluationColumnOptions: async () => [{ field: 'valuation__pe', label: '扩展估值' }],
      }
      if (name === '../api/screener') return { screenerApi: {
        runPreset: (...args: any[]) => request('preset', args),
        runConditions: (...args: any[]) => request('custom', args),
      } }
      if (name === '../lib/screenerConditions') return conditionsModule
      if (name === '../lib/format') return { fmtPrice: String, pctTone: () => '' }
      return {}
    },
  })
  function expand(node: any): any {
    if (!node || typeof node !== 'object') return node
    if (Array.isArray(node)) return node.map(expand)
    // 缓存/统计卡与本次交互无关，不执行它们的独立 hooks。
    if (typeof node.type === 'function') {
      if (['CachedCard', 'HitStatsCard'].includes(node.type.name)) return null
      return expand(node.type(node.props))
    }
    const ref = node.props?.ref
    if (ref) {
      const id = node.props.id ?? (node.type === 'input' ? node.props['aria-label'] ?? node.props.placeholder : 'results')
      const element = { focus: () => focused.push(id), scrollIntoView: () => scrolled.push(id) }
      if (typeof ref === 'function') ref(element)
      else ref.current = element
    }
    return { ...node, props: { ...node.props, children: expand(node.props?.children) } }
  }
  return {
    requests, toasts, invalidations, focused, scrolled, ApiError,
    render() { cursor = 0; return expand(exports.default()) },
  }
}

// 在实现提取前也能执行旧页面回归；新纯模块由下方单独加载。
let conditionsModule: any = {}
try { conditionsModule = await import('../src/lib/screenerConditions.ts') } catch (e) {
  if ((e as NodeJS.ErrnoException).code !== 'ERR_MODULE_NOT_FOUND') throw e
}

function all(node: any, predicate: (node: any) => boolean): any[] {
  if (!node || typeof node !== 'object') return []
  if (Array.isArray(node)) return node.flatMap(child => all(child, predicate))
  return [...(predicate(node) ? [node] : []), ...all(node.props?.children, predicate)]
}
function text(node: any): string {
  if (node == null || typeof node === 'boolean') return ''
  if (typeof node !== 'object') return String(node)
  if (Array.isArray(node)) return node.map(text).join('')
  return text(node.props?.children)
}
function button(tree: any, label: string) {
  const found = all(tree, n => ['button', 'Button'].includes(n.type) && text(n) === label)[0]
  assert.ok(found, `找不到按钮 ${label}`)
  return found
}
function openCustom(page: ReturnType<typeof harness>) {
  button(page.render(), '自定义条件选股展开 ▼').props.onClick()
  return page.render()
}
const inputs = (tree: any) => all(tree, n => n.type === 'input' && n.props.inputMode === 'decimal')
const presetCards = (tree: any) => all(tree, n => n.type === 'li' && text(n).includes('策略'))
const result = (total: number) => ({
  strategy: 'preset-2', total, rows: total ? [{ symbol: '000001.SZ', close: 10, change_pct: 0 }] : [],
  as_of: '2026-12-11', elapsed_ms: 12,
})

test('全部空白条件不发请求，提示并聚焦首条件；页尾说明基础 builder 可用', async () => {
  const page = harness()
  openCustom(page)
  await button(page.render(), '运行').props.onClick()
  const tree = page.render()
  assert.equal(page.requests.length, 0)
  assert.match(text(tree), /至少填写一条/)
  assert.equal(page.focused.length, 1)
  assert.doesNotMatch(text(tree), /自定义条件与参数调节请用桌面端/)
})

test('空白项忽略，0 合法；涨跌幅换算与 AND 顺序保留', async () => {
  const page = harness()
  let tree = openCustom(page)
  inputs(tree)[0].props.onChange({ target: { value: ' 0 ' } })
  button(page.render(), '+ 加条件（AND）').props.onClick()
  tree = page.render()
  inputs(tree)[1].props.onChange({ target: { value: '   ' } })
  void button(page.render(), '运行').props.onClick()
  assert.equal(page.requests.length, 1)
  assert.deepEqual(Array.from(page.requests[0].args[0]), ['change_pct >= 0'])
})

test('已填非法项不能被有效条件掩盖，标出具体项且聚焦；修正后才能运行', async () => {
  const page = harness()
  let tree = openCustom(page)
  inputs(tree)[0].props.onChange({ target: { value: '5' } })
  button(page.render(), '+ 加条件（AND）').props.onClick()
  tree = page.render()
  inputs(tree)[1].props.onChange({ target: { value: 'abc' } })
  void button(page.render(), '运行').props.onClick()
  tree = page.render()
  assert.equal(page.requests.length, 0)
  assert.match(text(tree), /第 2 项.*量比/)
  assert.equal(inputs(tree)[1].props['aria-invalid'], true)
  assert.equal(page.focused[0], inputs(tree)[1].props.id)
  inputs(tree)[1].props.onChange({ target: { value: '0' } })
  void button(page.render(), '运行').props.onClick()
  assert.deepEqual(Array.from(page.requests[0].args[0]), ['change_pct >= 0.05', 'vol_ratio_5d >= 0'])
})

for (const total of [3, 0]) {
  test(`预设成功 ${total} 命中：运行卡片旁持久反馈，查看结果可聚焦并滚动`, async () => {
    const page = harness()
    let tree = page.render()
    void button(presetCards(tree)[1], '运行').props.onClick()
    tree = page.render()
    assert.match(text(presetCards(tree)[1]), /运行中/)
    page.requests[0].resolve(result(total))
    await new Promise(resolve => setImmediate(resolve))
    tree = page.render()
    const card = presetCards(tree)[1]
    assert.match(text(card), total ? /命中 3 只/ : /无标的命中/)
    assert.equal(all(presetCards(tree)[0], n => n.props.role === 'status').length, 0)
    button(card, '查看结果').props.onClick()
    assert.equal(page.focused.length, 1)
    assert.equal(page.scrolled.length, 1)
    const section = all(tree, n => n.type === 'section' && n.props.tabIndex === -1)[0]
    assert.ok(section)
    if (!total) assert.match(text(section), /无标的命中/)
    assert.equal(page.invalidations.length, 1)
  })
}

test('预设失败在原操作卡片内显示错误，重试清除旧反馈，收起后不留失效结果入口', async () => {
  const page = harness()
  void button(presetCards(page.render())[1], '运行').props.onClick()
  page.requests[0].reject(new page.ApiError('数据尚未就绪'))
  await new Promise(resolve => setImmediate(resolve))
  let tree = page.render()
  assert.match(text(presetCards(tree)[1]), /数据尚未就绪/)
  assert.equal(all(presetCards(tree)[1], n => n.props.role === 'alert').length, 1)
  assert.equal(all(tree, n => text(n) === '查看结果' && n.type === 'button').length, 0)
  void button(presetCards(tree)[1], '运行').props.onClick()
  tree = page.render()
  assert.doesNotMatch(text(presetCards(tree)[1]), /数据尚未就绪/)
  page.requests[1].resolve(result(0))
  await new Promise(resolve => setImmediate(resolve))
  tree = page.render()
  button(tree, '收起').props.onClick()
  assert.equal(all(page.render(), n => text(n) === '查看结果' && n.type === 'button').length, 0)
})

test('多资产预设跟随所选类别；全部类别采用股票默认值', async () => {
  const page = harness()
  let tree = page.render()
  const filter = all(tree, n => n.type === 'button' && text(n) === 'ETF')[0]
  assert.ok(filter)
  filter.props.onClick()
  tree = page.render()
  assert.equal(presetCards(tree).length, 2)
  void button(presetCards(tree)[0], '运行').props.onClick()
  assert.equal(page.requests[0].args[1], 'etf')
  page.requests[0].resolve(result(0))
  await new Promise(resolve => setImmediate(resolve))

  tree = page.render()
  all(tree, n => n.type === 'button' && text(n) === '全部')[0].props.onClick()
  void button(presetCards(page.render())[0], '运行').props.onClick()
  assert.equal(page.requests[1].args[1], 'stock')
})

test('自定义请求同样就地反馈，运行中按钮禁用且不能重复发起', async () => {
  const page = harness()
  const tree = openCustom(page)
  inputs(tree)[0].props.onChange({ target: { value: '0' } })
  const runButton = button(page.render(), '运行')
  void runButton.props.onClick()
  void runButton.props.onClick()
  assert.equal(page.requests.length, 1)
  assert.equal(button(page.render(), '运行').props.disabled, true)
  page.requests[0].reject(new Error('网络失败'))
  await new Promise(resolve => setImmediate(resolve))
  assert.match(text(page.render()), /网络失败/)
})
