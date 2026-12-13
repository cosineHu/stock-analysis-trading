import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'
import * as paperState from '../src/lib/paperState.ts'
import * as paperRounds from '../src/lib/paperRounds.ts'
import * as paperNav from '../src/lib/paperNav.ts'

// 执行真实页面的 handler/渲染分支；所有 API 都是受控假函数，不访问后端。
function harness() {
  let cursor = 0
  const slots: any[] = []
  const queries: Record<string, any> = {}
  const retried: string[] = []
  const requests: { body: any; resolve: () => void; reject: (error: Error) => void }[] = []
  const defaults: Record<string, unknown> = {
    overview: { initialized: true, holdings: [] }, orders: { orders: [] }, trades: { fills: [] },
    stats: { rounds: 0 }, rounds: { rounds: [] }, nav: { nav: [] }, compare: { accounts: [] },
  }
  for (const [key, data] of Object.entries(defaults)) {
    queries[key] = {
      data, isPending: false, isError: false, isFetching: false, error: null,
      refetch: () => { retried.push(key) },
    }
  }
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
  }
  const jsx = (type: any, props: any) => ({ type, props })
  const exports: any = {}
  const compiled = ts.transpileModule(
    readFileSync(new URL('../src/pages/PaperPage.tsx', import.meta.url), 'utf8'),
    { compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX } },
  ).outputText
  runInNewContext(compiled, {
    exports,
    require(name: string) {
      if (name === 'react') return react
      if (name === 'react/jsx-runtime') return { jsx, jsxs: jsx }
      if (name === '@tanstack/react-query') return {
        useQuery: ({ queryKey }: any) => queries[queryKey[1]],
        useQueryClient: () => ({ invalidateQueries() {} }),
      }
      if (name === 'antd-mobile') return {
        Button: 'Button', Popup: 'Popup', Segmented: 'Segmented', Dialog: {}, Toast: { show() {} },
      }
      if (name === 'react-router-dom') return { Link: 'Link' }
      if (name === '../api/client') return { ApiError: Error }
      if (name === '../api/paper') return {
        paperApi: {
          placeOrder: (body: unknown) => new Promise<void>((resolve, reject) => requests.push({ body, resolve, reject })),
        },
      }
      if (name === '../lib/paperState') return paperState
      if (name === '../lib/paperRounds') return paperRounds
      if (name === '../lib/paperNav') return paperNav
      if (name === '../lib/format') return { fmtPrice: String, pctTone: () => '' }
      throw new Error(`Unexpected import: ${name}`)
    },
  })
  function expand(node: any): any {
    if (Array.isArray(node)) return node.map(expand)
    if (!node || typeof node !== 'object') return node
    if (typeof node.type === 'function') return expand(node.type(node.props))
    return { ...node, props: { ...node.props, children: expand(node.props?.children) } }
  }
  let tree: any
  const nodes = (): any[] => {
    const walk = (node: any): any[] => Array.isArray(node) ? node.flatMap(walk)
      : node && typeof node === 'object' ? [node, ...walk(node.props?.children)] : []
    return walk(tree)
  }
  return {
    queries, retried, requests,
    render() { cursor = 0; tree = expand(exports.default()); return this },
    input(id: string) { return nodes().find(node => node.props?.id === id) },
    button(text: string) { return nodes().find(node => node.props?.children === text) },
    text() {
      const walk = (node: any): string => Array.isArray(node) ? node.map(walk).join('')
        : node && typeof node === 'object' ? walk(node.props?.children) : typeof node === 'string' ? node : ''
      return walk(tree)
    },
  }
}

for (const [key, label, empty] of [['orders', '委托', '暂无委托'], ['trades', '成交台账', '暂无成交']]) {
  test(`${label}: loading/error are not empty and inline retry uses only its own query`, () => {
    const page = harness()
    Object.assign(page.queries[key], { data: undefined, isPending: true, isFetching: true })
    page.render()
    assert.ok(page.text().includes(`${label}加载中`))
    assert.ok(!page.text().includes(empty))
    Object.assign(page.queries[key], { isPending: false, isFetching: false, isError: true, error: new Error('离线') })
    page.render()
    assert.ok(page.text().includes(`${label}加载失败`))
    assert.ok(!page.text().includes(empty))
    page.button('重试').props.onClick()
    assert.deepEqual(page.retried, [key])
    Object.assign(page.queries[key], { isError: false, data: key === 'orders' ? { orders: [] } : { fills: [] } })
    page.render()
    assert.ok(page.text().includes(empty))
  })
}

test('回合统计失败时仍展示独立成功的回合明细', () => {
  const page = harness()
  Object.assign(page.queries.stats, { data: undefined, isError: true, error: new Error('统计离线') })
  page.queries.rounds.data = { rounds: [{ symbol: '600519.SH', open_date: '2026-03-02', close_date: '2026-03-05', qty: 100, holding_days: 3, pnl: 20, pnl_pct: 2 }] }
  page.render()
  assert.ok(page.text().includes('回合统计加载失败'))
  assert.ok(page.text().includes('600519.SH'))
  assert.ok(page.text().includes('2026-03-02'))
})

test('cached rows survive refresh failure and cached empty is explicitly historical, not current empty', () => {
  const page = harness()
  Object.assign(page.queries.orders, {
    data: { orders: [{ id: '1', symbol: 'CACHED.SH', side: 'buy', qty: 100, status: 'filled' }] },
    isError: true, error: new Error('离线'),
  })
  page.render()
  assert.ok(page.text().includes('CACHED.SH'))
  assert.ok(page.text().includes('刷新失败，保留上次数据'))
  page.queries.orders.data = { orders: [] }
  page.render()
  assert.ok(!page.text().includes('暂无委托'))
  assert.ok(page.text().includes('上次加载结果为空，当前状态未确认'))
})

test('actual submit rejects invalid drafts; same-render double submit is blocked; rejection retains draft', async () => {
  const page = harness().render()
  page.input('paper-symbol').props.onChange({ target: { value: '  ' } })
  page.input('paper-qty').props.onChange({ target: { value: '100' } })
  page.render()
  await page.button('提交委托').props.onClick()
  assert.equal(page.requests.length, 0)
  assert.ok(page.render().text().includes('请输入股票代码'))
  assert.equal(page.input('paper-symbol').props['aria-invalid'], true)
  page.input('paper-symbol').props.onChange({ target: { value: ' 600519.sh ' } })
  for (const qty of ['', '0', '-1', '1.2', 'NaN', 'Infinity', '9007199254740992']) {
    page.input('paper-qty').props.onChange({ target: { value: qty } })
    page.render()
    await page.button('提交委托').props.onClick()
    assert.equal(page.requests.length, 0, qty)
  }
  page.input('paper-qty').props.onChange({ target: { value: '100' } })
  page.render()
  const submit = page.button('提交委托').props.onClick
  submit()
  submit()
  assert.equal(page.requests.length, 1)
  assert.equal(page.requests[0].body.symbol, '600519.SH')
  assert.equal(page.requests[0].body.qty, 100)
  page.render()
  assert.equal(page.button('提交委托').props.disabled, true)
  page.requests[0].reject(new Error('可卖数量不足'))
  await new Promise(resolve => setImmediate(resolve))
  page.render()
  assert.equal(page.input('paper-symbol').props.value, ' 600519.sh ')
  assert.equal(page.input('paper-qty').props.value, '100')
  assert.ok(page.text().includes('可卖数量不足（草稿已保留）'), page.text())
  assert.equal(page.button('提交委托').props.disabled, false)
  page.button('提交委托').props.onClick()
  assert.equal(page.requests.length, 2)
  page.requests[1].resolve()
  await new Promise(resolve => setImmediate(resolve))
  page.render()
  assert.equal(page.input('paper-symbol').props.value, '')
  assert.equal(page.input('paper-qty').props.value, '')
})
