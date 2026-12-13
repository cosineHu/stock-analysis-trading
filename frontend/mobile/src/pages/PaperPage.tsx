import { useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { Button, Dialog, Popup, Segmented, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import { paperApi } from '../api/paper'
import type { PaperOrder, PaperRound } from '../api/paper'
import { fmtPrice, pctTone } from '../lib/format'
import { fmtDrawdown, fmtRatio, hasRoundStats, newestFirst } from '../lib/paperRounds'
import { navPaths, toNavPoints } from '../lib/paperNav'
import { paperCollectionState, paperErrorMessage, validatePaperOrderDraft } from '../lib/paperState'

// 模拟盘页（mobile-paper 票）：桌面 custom/paper 单账户核心能力的移动形态。
// 建户初始化卡（M37，原死胡同「请先在桌面端创建账户」收编移动端）+
// 总览卡（现金/市值/总资产/总盈亏）+ 持仓（T+1 可卖数量）+ 委托（pending 可撤）
// + 成交台账 + 下单 Popup（市价/次日开盘/收盘价）。
// M110：回合统计条（/paper/stats）+ 回合明细折叠段（/paper/rounds，FIFO 配对）
// 收编——此前「回合明细留桌面」，但后端两面早已现成、只读无写、纯数值无图表，
// 属于移动端真该有的东西。
// M112：净值曲线（/paper/nav，SVG 双线重定基基点=100）+ 账户对比（/paper/compare
// 只读横排，含每日净值的 day_change_pct 与自动规则启用数）也收编——两接口
// 皆只读；多账户管理/冻结/跟单规则写面/费率参数化仍留桌面。
// 语义：收盘后市价单排队到下一开盘（status=pending 非 bug，T+1）；卖出受
// available_qty 约束，后端拒绝时错误文案原样透出。
// 金额展示：元（2 位小数）；盈亏色 A 股语义红涨绿跌。

const ORDER_TYPE_LABEL: Record<string, string> = {
  market: '市价', next_open: '次日开盘', close: '收盘价',
}
const STATUS_META: Record<string, { label: string; cls: string }> = {
  pending: { label: '排队中', cls: 'border-sky-500/40 bg-sky-500/15 text-sky-400' },
  filled: { label: '已成交', cls: 'border-emerald-500/40 bg-emerald-500/15 text-emerald-400' },
  cancelled: { label: '已撤单', cls: 'border-slate-600/40 bg-slate-600/15 text-slate-500' },
  expired: { label: '已过期', cls: 'border-amber-500/40 bg-amber-500/15 text-amber-400' },
}

const QK = ['paper'] as const

// 仅用于本页：请求状态和数据内容独立，后台刷新失败不得吞掉已有数据。
function PaperData(props: {
  label: string
  data?: readonly unknown[]
  query: {
    isPending: boolean
    isError: boolean
    isFetching: boolean
    error: unknown
    refetch: () => unknown
  }
  empty?: string
  children: ReactNode
}) {
  const { query, label } = props
  const state = paperCollectionState({ ...query, data: props.data })
  return (
    <div aria-busy={query.isFetching}>
      {state.phase === 'loading' && (
        <p role="status" className="py-3 text-center text-xs text-slate-500">{label}加载中…</p>
      )}
      {query.isError && (
        <div role="alert" className="mb-2 rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          <p>
            {label}{state.hasData ? '刷新失败，保留上次数据（可能已过期）' : '加载失败'}
            ：{paperErrorMessage(query.error)}
          </p>
          {state.hasData && props.data?.length === 0 && <p>上次加载结果为空，当前状态未确认。</p>}
          <button type="button" disabled={query.isFetching}
            aria-label={`重试${label}`} onClick={() => void query.refetch()}
            className="mt-2 rounded border border-rose-500/40 px-3 py-1 disabled:opacity-50">
            {query.isFetching ? '重试中…' : '重试'}
          </button>
        </div>
      )}
      {state.refreshing && (
        <p role="status" className="mb-2 text-xs text-slate-500">{label}刷新中，当前显示上次数据…</p>
      )}
      {state.phase === 'empty' && props.empty && !state.refreshing && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-center text-xs text-slate-500">{props.empty}</p>
      )}
      {state.hasData && (props.data?.length ?? 0) > 0 && props.children}
    </div>
  )
}

function fmtMoney(v: number | null | undefined): string {
  if (v == null || Number.isNaN(v)) return '—'
  return v.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

// ── [M112] 净值走势：双线重定基（基点=100 是呈现口径不是真实净值）。
// 基准线只在真实读到 000300.SH 的日子有值——缺席日不补点，图例随线在不在。
// <2 点不成线：显示最新净值数字 + 说明，不画「一条竖线」冒充走势。
const NAV_W = 326
const NAV_H = 116

function NavSection(props: {
  navRows: { date: string; nav: number; benchmark_close?: number | null }[]
}) {
  const { navRows } = props
  const points = toNavPoints(navRows)
  const paths = navPaths(points, NAV_W, NAV_H)
  const last = points[points.length - 1]
  return (
    <section className="mb-4">
      <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
        净值走势
        {paths.main ? ' · 基点=100' : ''}
      </h2>
      <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
        {!paths.main ? (
          <p className="py-1 text-[11px] text-slate-500">
            {last
              ? `最新净值 ${fmtMoney(navRows[navRows.length - 1]?.nav)}（${last.date}）· 净值点不足，暂不成线`
              : '暂无净值记录（首个交易日收盘后生成）'}
          </p>
        ) : (
          <>
            <svg viewBox={`0 0 ${NAV_W} ${NAV_H}`} className="h-[116px] w-full" role="img"
              aria-label="账户净值与沪深300基准走势（重定基）">
              {paths.bench && (
                <path d={paths.bench} fill="none" stroke="#64748b" strokeWidth="1.5"
                  strokeDasharray="3 3" strokeLinejoin="round" />
              )}
              <path d={paths.main} fill="none" stroke="#e11d48" strokeWidth="2"
                strokeLinejoin="round" strokeLinecap="round" />
            </svg>
            <div className="mt-1.5 flex items-center gap-3 text-[10px] text-slate-500">
              <span className="flex items-center gap-1">
                <span className="inline-block h-0.5 w-3.5 rounded bg-rose-600" /> 本账户
              </span>
              {paths.bench && (
                <span className="flex items-center gap-1">
                  <span className="inline-block h-0.5 w-3.5 rounded border-t border-dashed border-slate-500" />
                  沪深300（基准）
                </span>
              )}
              <span className="ml-auto font-mono">
                {points[0].date} → {last.date}
              </span>
            </div>
          </>
        )}
      </div>
    </section>
  )
}

// ── [M112] 账户对比：只读横排（当前账户高亮）。pnl_pct/day_change_pct 为
// 百分比数值（后端已 ×100）；auto_enabled 只呈现数量——规则的启停写面在桌面。
function CompareSection(props: {
  rows: {
    account: string
    name: string
    total: number
    pnl_pct: number | null
    day_change_pct: number | null
    rounds: number
    win_rate: number | null
    holdings_count: number
    auto_enabled: number
    estimating: boolean
  }[]
  current: string
}) {
  const { rows, current } = props
  if (rows.length === 0) return null
  return (
    <section className="mb-4">
      <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
        账户对比 · {rows.length} 个
      </h2>
      <ul className="space-y-2">
        {rows.map(r => (
          <li key={r.account}
            className={`rounded-xl border p-3 ${
              r.account === current ? 'border-sky-500/50 bg-sky-500/5' : 'border-slate-800 bg-slate-900/60'
            }`}>
            <div className="flex items-center justify-between">
              <p className="text-[13px] text-slate-100">
                {r.name}
                {r.account === current && (
                  <span className="ml-1.5 rounded border border-sky-500/40 px-1 py-px text-[9px] text-sky-400">
                    当前
                  </span>
                )}
                {r.estimating && (
                  <span className="ml-1.5 rounded border border-amber-500/40 px-1 py-px text-[9px] text-amber-400">
                    实时估值
                  </span>
                )}
              </p>
              <span className="font-mono text-[13px] text-slate-100">{fmtMoney(r.total)}</span>
            </div>
            <div className="mt-1 grid grid-cols-4 gap-x-2 text-[10px] text-slate-500">
              <span>
                总盈亏{' '}
                <span className={`font-mono ${pctTone(r.pnl_pct ?? 0)}`}>
                  {r.pnl_pct != null ? `${r.pnl_pct > 0 ? '+' : ''}${r.pnl_pct.toFixed(2)}%` : '—'}
                </span>
              </span>
              <span>
                今日{' '}
                <span className={`font-mono ${pctTone(r.day_change_pct ?? 0)}`}>
                  {r.day_change_pct != null ? `${r.day_change_pct > 0 ? '+' : ''}${r.day_change_pct.toFixed(2)}%` : '—'}
                </span>
              </span>
              <span>
                胜率{' '}
                <span className="font-mono text-slate-300">
                  {/* 0 回合的 win_rate=0 是后端空账户口径，不是「胜率 0」的事实
                      （M110 纪律同源：一排 0 会冒充统计结论）→ 未开张显「—」 */}
                  {r.rounds > 0 && r.win_rate != null ? `${r.win_rate.toFixed(1)}%` : '—'}
                </span>
              </span>
              <span>持仓 <span className="font-mono text-slate-300">{r.holdings_count}</span></span>
            </div>
            {r.auto_enabled > 0 && (
              <p className="mt-1 text-[10px] text-slate-600">自动规则 {r.auto_enabled} 条启用 · 启停在桌面端</p>
            )}
          </li>
        ))}
      </ul>
    </section>
  )
}

/** M37 建户卡：未初始化时的移动端自足入口（原死胡同「请先在桌面端创建账户」）。
 *  仅两参——初始资金（必填正数，元）+ 账户名（可选，缺省后端取账户 id）；
 *  费率三参/排队策略走后端默认（桌面 PaperSettings 管高级项，页尾「不做」边界不变）。 */
function InitCard(props: {
  onCreate: (initialCash: number, name: string) => void
  creating: boolean
}) {
  const [cash, setCash] = useState('')
  const [name, setName] = useState('')
  const inputCls =
    'w-full rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2 text-sm text-slate-100 outline-none focus:border-sky-500/60'
  const submit = () => {
    const n = Number(cash)
    if (!Number.isFinite(n) || n <= 0) {
      Toast.show({ content: '初始资金必须是正数（元）', position: 'top' })
      return
    }
    props.onCreate(n, name)
  }
  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4">
      <p className="text-sm font-semibold text-slate-100">初始化模拟账户</p>
      <p className="mt-1 text-xs text-slate-500">
        创建后即可模拟下单（T+1 撮合；费用 = 佣金 + 印花税 + 滑点，走默认费率）
      </p>
      <div className="mt-3 space-y-2">
        <input
          className={inputCls}
          value={cash}
          onChange={e => setCash(e.target.value)}
          placeholder="初始资金（元），如 100000"
          inputMode="decimal"
        />
        <input
          className={inputCls}
          value={name}
          onChange={e => setName(e.target.value)}
          placeholder="账户名（可选）"
          maxLength={20}
        />
      </div>
      <Button
        block
        color="primary"
        size="small"
        className="mt-3"
        loading={props.creating}
        disabled={cash.trim() === ''}
        onClick={submit}
      >
        创建账户
      </Button>
    </div>
  )
}

export default function PaperPage() {
  const qc = useQueryClient()
  const [orderOpen, setOrderOpen] = useState(false)
  const [creating, setCreating] = useState(false)
  const [side, setSide] = useState<'buy' | 'sell'>('buy')
  const [symbol, setSymbol] = useState('')
  const [qty, setQty] = useState('')
  const [orderType, setOrderType] = useState('market')
  const [pending, setPending] = useState(false)
  const submitting = useRef(false)
  const [draftError, setDraftError] = useState<string | null>(null)
  const [orderError, setOrderError] = useState<string | null>(null)

  const ovQ = useQuery({ queryKey: [...QK, 'overview'], queryFn: paperApi.overview })
  const ordersQ = useQuery({ queryKey: [...QK, 'orders'], queryFn: paperApi.orders })
  const tradesQ = useQuery({ queryKey: [...QK, 'trades'], queryFn: paperApi.trades })
  // M110：回合统计 + 明细（只读两面，桌面同源）。账户未初始化时后端仍回空统计，
  // 但渲染层按 hasRoundStats 隐藏整条——「一排 0」会被读成「已实现 0 元」。
  const statsQ = useQuery({ queryKey: [...QK, 'stats'], queryFn: paperApi.stats })
  const roundsQ = useQuery({ queryKey: [...QK, 'rounds'], queryFn: paperApi.rounds })
  // M112：净值序列（含 benchmark_close 缺席口径）+ 全账户对比（只读）
  const navQ = useQuery({ queryKey: [...QK, 'nav'], queryFn: paperApi.nav, staleTime: 5 * 60_000 })
  const compareQ = useQuery({ queryKey: [...QK, 'compare'], queryFn: paperApi.compare, staleTime: 60_000 })

  const ov = ovQ.data
  const holdings = ov?.holdings ?? []
  const orders = ordersQ.data?.orders ?? []
  const fills = tradesQ.data?.fills ?? []
  const stats = statsQ.data
  const rounds = newestFirst(roundsQ.data?.rounds)

  const invalidate = () => {
    void qc.invalidateQueries({ queryKey: QK })
  }

  /** M37 建户：移动端自足初始化 default 账户（费率走后端默认，桌面管高级项）。 */
  const create = async (initialCash: number, name: string) => {
    if (creating) return
    setCreating(true)
    try {
      await paperApi.createAccount({
        initial_cash: initialCash,
        ...(name.trim() ? { name: name.trim() } : {}),
      })
      Toast.show({ content: '账户已创建' })
      invalidate()
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '创建失败，请稍后重试',
        position: 'top',
      })
    } finally {
      setCreating(false)
    }
  }

  const submit = async () => {
    // ref 同步加锁，覆盖 React 下一次 render 前发生的第二次点击。
    if (submitting.current) return
    const error = validatePaperOrderDraft({ symbol, qty })
    setDraftError(error)
    setOrderError(null)
    if (error) return
    const n = Number(qty)
    submitting.current = true
    setPending(true)
    try {
      await paperApi.placeOrder({
        symbol: symbol.trim().toUpperCase(),
        side,
        qty: n,
        order_type: orderType,
      })
      Toast.show({ content: '委托已提交' })
      setOrderOpen(false)
      setSymbol('')
      setQty('')
      invalidate()
    } catch (err) {
      // 拒绝时弹窗及所有草稿字段原样保留，错误就地呈现而非一闪而过。
      setOrderError(paperErrorMessage(err, '下单失败，请稍后重试'))
    } finally {
      submitting.current = false
      setPending(false)
    }
  }

  const onCancel = async (o: PaperOrder) => {
    const ok = await Dialog.confirm({ content: `撤单「${o.side === 'buy' ? '买入' : '卖出'} ${o.symbol} ${o.qty}股」？` })
    if (!ok) return
    try {
      await paperApi.cancelOrder(o.id)
      Toast.show({ content: '已撤单' })
      invalidate()
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '撤单失败',
        position: 'top',
      })
    }
  }

  const inputCls =
    'w-full rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2 text-sm text-slate-100 outline-none focus:border-sky-500/60'

  return (
    <div className="min-h-[70vh]">
      <PaperData label="账户总览" query={ovQ} data={ov ? [ov] : undefined}>
        {null}
      </PaperData>

      {ov && !ov.initialized && (
        <InitCard onCreate={create} creating={creating} />
      )}

      {ov?.initialized && (
        <>
          {/* 总览卡 */}
          <section className="mb-4 rounded-xl border border-slate-800 bg-slate-900/60 p-4">
            <div className="flex items-center justify-between">
              <p className="text-xs text-slate-400">总资产</p>
              <span className={`rounded border px-1.5 py-0.5 text-[10px] leading-none ${
                ov.status === 'frozen'
                  ? 'border-amber-500/40 bg-amber-500/15 text-amber-400'
                  : 'border-emerald-500/40 bg-emerald-500/15 text-emerald-400'
              }`}>
                {ov.status === 'frozen' ? '已冻结' : '运行中'}
              </span>
            </div>
            <p className="mt-1 font-mono text-2xl font-semibold text-slate-100">{fmtMoney(ov.total)}</p>
            <div className="mt-2 grid grid-cols-2 gap-2 text-xs">
              <p className="text-slate-500">可用现金 <span className="font-mono text-slate-200">{fmtMoney(ov.cash)}</span></p>
              <p className="text-slate-500">持仓市值 <span className="font-mono text-slate-200">{fmtMoney(ov.market_value)}</span></p>
              <p className="col-span-2 text-slate-500">
                总盈亏{' '}
                <span className={`font-mono ${pctTone(ov.total_pnl && ov.total_pnl > 0 ? 1 : ov.total_pnl && ov.total_pnl < 0 ? -1 : 0)}`}>
                  {fmtMoney(ov.total_pnl)}
                </span>
                <span className="ml-2 text-slate-600">初始 {fmtMoney(ov.initial_cash)}</span>
              </p>
            </div>
            <Button
              block
              color="primary"
              size="small"
              className="mt-3"
              onClick={() => setOrderOpen(true)}
            >
              下单（买入 / 卖出）
            </Button>
          </section>

          {/* [M112] 净值走势（双线重定基基点=100；基准仅真实读到 000300.SH 的日子入图） */}
          <PaperData label="净值走势" query={navQ} data={navQ.data?.nav}
            empty="暂无净值记录（首个交易日收盘后生成）">
            <NavSection navRows={navQ.data?.nav ?? []} />
          </PaperData>

          {/* [M112] 账户对比（/paper/compare 只读；空壳目录后端已剔除） */}
          <PaperData label="账户对比" query={compareQ} data={compareQ.data?.accounts} empty="暂无可对比账户">
            <CompareSection rows={compareQ.data?.accounts ?? []} current={ov.account_id ?? 'default'} />
          </PaperData>

          {/* 持仓 */}
          <section className="mb-4">
            <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
              持仓 {holdings.length > 0 ? `· ${holdings.length} 只` : ''}
            </h2>
            {holdings.length === 0 ? (
              <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-center text-xs text-slate-500">
                暂无持仓
              </p>
            ) : (
              <ul className="space-y-2">
                {holdings.map(h => (
                  <li key={h.symbol} className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
                    <div className="flex items-center justify-between">
                      <Link to={`/stock-detail?symbol=${encodeURIComponent(h.symbol)}`}>
                        <p className="text-sm font-medium text-slate-100">{h.symbol}</p>
                      </Link>
                      <p className="font-mono text-sm text-slate-100">{fmtPrice(h.last_price)}</p>
                    </div>
                    <div className="mt-1.5 grid grid-cols-2 gap-x-3 gap-y-1 text-[11px] text-slate-500">
                      <span>数量 {h.qty}（可卖 {h.available_qty}）</span>
                      <span>成本 {fmtPrice(h.avg_cost)}</span>
                      <span>市值 <span className="font-mono text-slate-300">{fmtMoney(h.market_value)}</span></span>
                      <span>
                        盈亏 <span className={`font-mono ${pctTone(h.pnl)}`}>{fmtMoney(h.pnl)}</span>
                        <span className={`ml-1 font-mono ${pctTone(h.pnl_pct)}`}>
                          {h.pnl_pct != null ? `${h.pnl_pct > 0 ? '+' : ''}${(h.pnl_pct * 100).toFixed(2)}%` : ''}
                        </span>
                      </span>
                    </div>
                  </li>
                ))}
              </ul>
            )}
          </section>

          {/* 委托 */}
          <section className="mb-4">
            <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">委托 {orders.length > 0 ? `· ${orders.length} 条` : ''}</h2>
            <PaperData label="委托" query={ordersQ} data={ordersQ.data?.orders} empty="暂无委托">
              <ul className="space-y-1.5">
                {orders.slice(0, 20).map(o => {
                  const meta = STATUS_META[o.status]
                  return (
                    <li key={o.id} className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
                      <div className="flex items-center justify-between">
                        <p className="text-[13px] text-slate-100">
                          <span className={o.side === 'buy' ? 'text-red-400' : 'text-emerald-400'}>
                            {o.side === 'buy' ? '买入' : '卖出'}
                          </span>
                          {' '}{o.symbol} {o.qty}股
                        </p>
                        <div className="flex items-center gap-1.5">
                          <span className="text-[10px] text-slate-500">{ORDER_TYPE_LABEL[o.order_type] ?? o.order_type}</span>
                          {meta && <span className={`rounded border px-1.5 py-0.5 text-[10px] leading-none ${meta.cls}`}>{meta.label}</span>}
                        </div>
                      </div>
                      <div className="mt-1 flex items-center justify-between text-[10px] text-slate-500">
                        <span>
                          {o.status === 'filled' && o.fill_price != null
                            ? `成交价 ${fmtPrice(o.fill_price)} · 费用 ${fmtMoney(o.fees)}`
                            : o.ref_price != null ? `参考价 ${fmtPrice(o.ref_price)}` : '—'}
                          {o.reason ? ` · ${o.reason}` : ''}
                        </span>
                        {o.status === 'pending' && (
                          <button
                            type="button"
                            onClick={() => void onCancel(o)}
                            className="rounded border border-rose-500/30 px-2 py-0.5 text-rose-400 active:bg-rose-500/10"
                          >
                            撤单
                          </button>
                        )}
                      </div>
                    </li>
                  )
                })}
              </ul>
            </PaperData>
          </section>

          {/* 成交台账 */}
          <section className="mb-4">
            <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">成交台账 {fills.length > 0 ? `· ${fills.length} 笔` : ''}</h2>
            <PaperData label="成交台账" query={tradesQ} data={tradesQ.data?.fills} empty="暂无成交">
              <ul className="space-y-1.5">
                {fills.slice(0, 20).map(f => (
                  <li key={f.seq} className="flex items-center justify-between rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2 text-[12px]">
                    <span>
                      <span className={f.side === 'buy' ? 'text-red-400' : 'text-emerald-400'}>
                        {f.side === 'buy' ? '买入' : f.side === 'sell' ? '卖出' : '公司行为'}
                      </span>
                      {' '}{f.symbol} {f.qty != null ? `${f.qty}股` : ''}
                    </span>
                    <span className="font-mono text-slate-400">
                      {f.price != null ? fmtPrice(f.price) : '—'}
                      {f.date ? <span className="ml-2 text-[10px] text-slate-600">{f.date}</span> : null}
                    </span>
                  </li>
                ))}
              </ul>
            </PaperData>
          </section>

          {/* M110 回合（FIFO 配对）：统计条 + 明细。0 回合整体不渲染——一排 0
              会被读成「已实现 0 元」，而这其实是「还没有完整买卖回合」。 */}
          <PaperData label="回合统计" query={statsQ} data={stats ? [stats] : undefined}>
            {null}
          </PaperData>
          <PaperData label="回合明细" query={roundsQ} data={roundsQ.data?.rounds}>
            {null}
          </PaperData>
          {hasRoundStats(stats) && stats && (
            <section className="mb-4 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <div className="flex items-baseline gap-2">
                <h2 className="text-xs font-medium tracking-wider text-slate-500">回合统计（FIFO 配对）</h2>
                <span className="ml-auto font-mono text-[10px] text-slate-600">{stats.rounds} 回合</span>
              </div>
              <div className="mt-2 grid grid-cols-2 gap-x-3 gap-y-1.5 text-[11px] text-slate-500">
                <span>胜率 <span className="font-mono text-slate-200">{stats.win_rate.toFixed(2)}%</span></span>
                <span>盈亏比 <span className="font-mono text-slate-200">{fmtRatio(stats.profit_loss_ratio)}</span></span>
                <span>均持 <span className="font-mono text-slate-200">{stats.avg_holding_days} 天</span></span>
                <span>最大回撤 <span className="font-mono text-slate-200">{fmtDrawdown(stats.max_drawdown)}</span></span>
                <span className="col-span-2">
                  已实现盈亏{' '}
                  <span className={`font-mono ${pctTone(stats.realized_pnl)}`}>{fmtMoney(stats.realized_pnl)}</span>
                </span>
              </div>
            </section>
          )}
          {rounds.length > 0 && (
            <section className="mb-4 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <h2 className="text-xs font-medium tracking-wider text-slate-500">回合明细 · 最新在前</h2>
              <ul className="mt-2 space-y-1">
                {rounds.slice(0, 20).map((r: PaperRound) => (
                  <li
                    key={`${r.symbol}-${r.open_date}-${r.close_date}-${r.qty}`}
                    className="flex items-center justify-between rounded-lg bg-slate-800/30 px-2 py-1 text-[11px]"
                  >
                    <span className="min-w-0 truncate text-slate-300">
                      {r.symbol}
                      <span className="ml-1 text-[10px] text-slate-600">
                        {r.open_date} → {r.close_date} · {r.qty}股 · {r.holding_days}天
                      </span>
                    </span>
                    <span className={`shrink-0 font-mono ${pctTone(r.pnl)}`}>
                      {fmtMoney(r.pnl)}
                      <span className="ml-1">
                        {r.pnl_pct > 0 ? '+' : ''}{r.pnl_pct.toFixed(2)}%
                      </span>
                    </span>
                  </li>
                ))}
              </ul>
              {rounds.length > 20 && (
                <p className="mt-1 text-[10px] text-slate-600">仅显示最近 20 回合，完整明细见桌面端。</p>
              )}
            </section>
          )}

          <p className="px-1 text-[10px] leading-relaxed text-slate-600">
            收盘后市价单排队至下一开盘撮合（T+1）；卖出受可卖数量约束。多账户管理 / 冻结 / 跟单规则配置请用桌面端。
          </p>
        </>
      )}

      {/* 下单 Popup */}
      <Popup
        visible={orderOpen}
        onMaskClick={() => !pending && setOrderOpen(false)}
        bodyStyle={{
          background: '#0f172a',
          borderTopLeftRadius: 12,
          borderTopRightRadius: 12,
          padding: 16,
          maxHeight: '80vh',
          overflowY: 'auto',
        }}
      >
        <div className="space-y-3 text-xs text-slate-300">
          <h2 className="text-sm font-semibold text-slate-100">模拟盘下单</h2>
          <Segmented
            value={side}
            disabled={pending}
            onChange={v => setSide(v as 'buy' | 'sell')}
            options={[
              { value: 'buy', label: '买入' },
              { value: 'sell', label: '卖出' },
            ]}
          />
          <label htmlFor="paper-symbol" className="block">股票代码（必填）</label>
          <input
            id="paper-symbol"
            value={symbol}
            disabled={pending}
            aria-invalid={!!draftError && !symbol.trim()}
            aria-describedby={draftError ? 'paper-draft-error' : undefined}
            onChange={e => { setSymbol(e.target.value); setDraftError(null); setOrderError(null) }}
            placeholder="如 600519.SH"
            className={inputCls}
          />
          <label htmlFor="paper-qty" className="block">数量（股，必填正整数）</label>
          <input
            id="paper-qty"
            value={qty}
            disabled={pending}
            aria-invalid={!!draftError && (!Number.isSafeInteger(Number(qty)) || Number(qty) <= 0)}
            aria-describedby="paper-qty-hint paper-draft-error"
            onChange={e => { setQty(e.target.value); setDraftError(null); setOrderError(null) }}
            placeholder="如 100"
            inputMode="numeric"
            className={inputCls}
          />
          <p id="paper-qty-hint" className="text-[11px] text-slate-500">数量须为大于 0 的安全整数。</p>
          <p id="paper-draft-error" role={draftError ? 'alert' : undefined} className="text-xs text-rose-400">{draftError}</p>
          {orderError && <p role="alert" className="text-xs text-rose-400">{orderError}（草稿已保留）</p>}
          <Segmented
            value={orderType}
            disabled={pending}
            onChange={v => setOrderType(v as string)}
            options={[
              { value: 'market', label: '市价' },
              { value: 'next_open', label: '次日开盘' },
              { value: 'close', label: '收盘价' },
            ]}
          />
          <p className="text-[11px] leading-relaxed text-slate-500">
            费用 = 佣金 {(ov?.fees?.commission_pct ?? 0) * 100}% + 印花税 {(ov?.fees?.stamp_tax_pct ?? 0) * 100}%（卖出）+ 滑点 {ov?.fees?.slippage_bps ?? 0}bps。
          </p>
          <div className="flex gap-2">
            <Button block color="primary" loading={pending} disabled={pending} onClick={() => void submit()}>
              提交委托
            </Button>
            <Button block fill="outline" color="default" disabled={pending} onClick={() => setOrderOpen(false)}>
              取消
            </Button>
          </div>
        </div>
      </Popup>
    </div>
  )
}
