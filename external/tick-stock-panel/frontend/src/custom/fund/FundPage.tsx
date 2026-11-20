// 基金页（§10.11 基金 MVP）—— extensions 插槽页：
//   基金代码查询输入（6 位代码 + 类型 otc/exchange/reits/auto，auto=后端按后缀
//   推导）→ 资料卡（名称/类型/经理/规模/单位净值）+ 净值历史列表（日期/单位/
//   累计，最新在前）+ ETF/LOF 场内快照区（红涨 #e05252 / 绿跌 #3ca37a，场外基金
//   如实 degraded note）。数据走本仓 /api/fund/*（FundController 裸投影，经
//   ./api.ts）；degraded 黄条 + 空态/加载/错误沿 heatmap 分区呈现。
import { useState, type FormEvent } from 'react'
import { useQuery } from '@tanstack/react-query'
import { AlertTriangle, Loader2, PieChart, RefreshCw, Search } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { cn } from '@/lib/cn'
import { FundApiError, fundApi, fundQK, type FundSnapshot, type FundTypeParam } from './api'

/** 涨跌语义色（heatmap 同款：红涨 / 绿跌） */
const UP = '#e05252'
const DOWN = '#3ca37a'
const FLAT = '#94a3b8'

function pctColor(v: number | null): string {
  if (v == null || !Number.isFinite(v) || v === 0) return FLAT
  return v > 0 ? UP : DOWN
}

function fmtPctPoints(v: number | null): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

/** *_ratio 字段（0–1 比率）→ 百分数显示。上游命名分界：*_pct = 百分数，
 *  *_ratio = 比率（生产实证 510300.SH conc=0.232 与股票仓位 22.51% 同尺度）——
 *  按百分数直显差 100 倍（本仓 stock-analysis-trading M36 同修）。 */
function fmtRatioPct(v: number | null): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${(v * 100).toFixed(2)}%`
}

function fmtNum(v: number | null, digits = 4): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v.toFixed(digits)
}

function fmtBig(v: number | null): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v.toLocaleString('zh-CN')
}

/** 规模原值千分位展示（单位未披露，实测为元级大数——不换算不造单位） */
function fmtScale(v: number | null): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v.toLocaleString('zh-CN', { maximumFractionDigits: 2 })
}

function fmtDate(ms: number | null): string {
  if (ms == null || !Number.isFinite(ms)) return '—'
  return new Date(ms).toISOString().slice(0, 10)
}

function errText(err: unknown): string {
  if (err instanceof FundApiError) {
    return err.code ? `${err.message}（${err.code}）` : err.message
  }
  return err instanceof Error ? err.message : String(err)
}

/** 类型选择（auto=不传 type，后端按后缀/首位推导） */
const TYPE_OPTIONS: ReadonlyArray<{ value: FundTypeParam; label: string }> = [
  { value: 'auto', label: '自动' },
  { value: 'exchange', label: '场内 ETF/LOF' },
  { value: 'otc', label: '场外' },
  { value: 'reits', label: 'REITs' },
]

const DAYS_OPTIONS: ReadonlyArray<{ value: number; label: string }> = [
  { value: 30, label: '近一月' },
  { value: 92, label: '近三月' },
  { value: 365, label: '近一年' },
]

function Card({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <div className="overflow-hidden rounded-xl border border-border bg-surface/40">
      <div className="border-b border-border/60 px-3 py-2 text-xs font-semibold text-foreground">
        {title}
      </div>
      {children}
    </div>
  )
}

function Row({ label, value, mono = true, valueClass }: {
  label: string
  value: string
  mono?: boolean
  valueClass?: string
}) {
  return (
    <div className="flex items-center justify-between gap-2 border-b border-border/40 px-3 py-1.5 last:border-b-0">
      <span className="text-[10px] text-muted">{label}</span>
      <span className={cn('truncate text-[11px] text-foreground', mono && 'font-mono', valueClass)} title={value}>
        {value}
      </span>
    </div>
  )
}

export function FundPage() {
  const [input, setInput] = useState('159915')
  const [type, setType] = useState<FundTypeParam>('auto')
  const [days, setDays] = useState(365)
  // 查询参数提交式生效（防输入逐字符触发请求）
  const [query, setQuery] = useState<{ code: string; type: FundTypeParam; days: number }>({
    code: '159915',
    type: 'auto',
    days: 365,
  })

  const profileQ = useQuery({
    queryKey: fundQK.profile(query.code, query.type),
    queryFn: () => fundApi.profile(query.code, query.type),
  })
  const navQ = useQuery({
    queryKey: fundQK.nav(query.code, query.days, query.type),
    queryFn: () => fundApi.nav(query.code, query.days, query.type),
  })
  const snapshotQ = useQuery({
    queryKey: fundQK.snapshot(query.code, query.type),
    queryFn: () => fundApi.snapshot(query.code, query.type),
  })
  const holdingsQ = useQuery({
    queryKey: fundQK.holdings(query.code, query.type),
    queryFn: () => fundApi.holdings(query.code, query.type),
  })

  const submit = (e: FormEvent) => {
    e.preventDefault()
    const code = input.trim()
    if (!code) return
    setQuery({ code, type, days })
  }

  const profile = profileQ.data?.profile ?? null
  // 净值列表最新在前（拷贝反转，不改查询缓存原序）
  const navPoints = [...(navQ.data?.points ?? [])].reverse()
  const snapshot: FundSnapshot | null = snapshotQ.data?.snapshot ?? null

  return (
    <div className="flex h-full flex-col">
      <PageHeader
        title="基金"
        subtitle="基金资料 / 净值 / 场内快照（数据源 fuyao，TTL 缓存；无 key 时降级空态）"
        right={
          <button
            type="button"
            onClick={() => {
              profileQ.refetch()
              navQ.refetch()
              snapshotQ.refetch()
            }}
            className="inline-flex h-8 items-center gap-1.5 rounded-btn border border-border px-2.5 text-xs text-secondary hover:bg-elevated hover:text-foreground transition-colors cursor-pointer"
          >
            <RefreshCw className="h-3.5 w-3.5" />刷新
          </button>
        }
      />

      {/* 查询表单 */}
      <form onSubmit={submit} className="flex flex-wrap items-center gap-2 border-b border-border px-5 py-2">
        <div className="relative">
          <Search className="pointer-events-none absolute left-2 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted" />
          <input
            value={input}
            onChange={e => setInput(e.target.value)}
            placeholder="基金代码，如 159915 / 510300 / 025480.OF"
            className="h-8 w-64 rounded-btn border border-border bg-surface px-7 font-mono text-xs text-foreground placeholder:text-muted focus:border-accent/50 focus:outline-none"
          />
        </div>
        <select
          value={type}
          onChange={e => setType(e.target.value as FundTypeParam)}
          className="h-8 rounded-btn border border-border bg-surface px-2 text-xs text-foreground focus:border-accent/50 focus:outline-none"
        >
          {TYPE_OPTIONS.map(o => (
            <option key={o.value} value={o.value}>{o.label}</option>
          ))}
        </select>
        <select
          value={days}
          onChange={e => setDays(Number(e.target.value))}
          className="h-8 rounded-btn border border-border bg-surface px-2 text-xs text-foreground focus:border-accent/50 focus:outline-none"
        >
          {DAYS_OPTIONS.map(o => (
            <option key={o.value} value={o.value}>{o.label}</option>
          ))}
        </select>
        <button
          type="submit"
          className="inline-flex h-8 items-center gap-1.5 rounded-btn border border-accent/40 bg-accent/10 px-3 text-xs font-medium text-accent hover:bg-accent/20 transition-colors cursor-pointer"
        >
          查询
        </button>
      </form>

      <div className="min-h-0 flex-1 overflow-y-auto p-4">
        <div className="mx-auto grid max-w-5xl gap-3 lg:grid-cols-2">
          {/* ── 资料卡 ─────────────────────────────── */}
          <Card title="基金资料">
            {profileQ.isError ? (
              <div className="px-3 py-3 text-xs text-danger">加载失败：{errText(profileQ.error)}</div>
            ) : profileQ.isPending ? (
              <div className="flex h-32 items-center justify-center gap-2 text-xs text-muted">
                <Loader2 className="h-4 w-4 animate-spin" />加载中…
              </div>
            ) : profileQ.data?.degraded || !profile ? (
              <div className="px-3 py-3">
                {profileQ.data?.degraded && (
                  <div className="mb-2 flex items-start gap-2 text-xs text-warning">
                    <AlertTriangle className="mt-px h-3.5 w-3.5 shrink-0" />
                    <span>数据降级{profileQ.data.note ? `：${profileQ.data.note}` : ''}</span>
                  </div>
                )}
                <EmptyState icon={PieChart} title="暂无基金资料" hint={profileQ.data?.note ?? undefined} />
              </div>
            ) : (
              <>
                <div className="px-3 py-2">
                  <div className="text-sm font-medium text-foreground">{profile.fund_name ?? profile.thscode}</div>
                  <div className="mt-0.5 flex items-center gap-2 font-mono text-[10px] text-muted">
                    <span>{profile.thscode}</span>
                    <span className="rounded-full border border-border px-1.5 text-[10px] text-secondary">
                      {profileQ.data?.fund_type ?? '—'}
                    </span>
                  </div>
                </div>
                <Row label="基金管理人" value={profile.mgmt_name ?? '—'} mono={false} />
                <Row
                  label="基金经理"
                  value={profile.managers.length > 0
                    ? profile.managers.map(m => `${m.manager_name}（任职回报 ${fmtPctPoints(m.tenure_return_pct)}）`).join('；')
                    : profile.manager_name ?? '—'}
                  mono={false}
                />
                {/* 规模为上游原值（单位未披露，实测为元级大数）——千分位展示不换算 */}
                <Row label="基金规模" value={fmtScale(profile.fund_scale)} />
                <Row label="最新单位净值" value={fmtNum(profile.unit_nav, 4)} />
                <Row label="成立日期" value={fmtDate(profile.estab_date_ms)} />
              </>
            )}
          </Card>

          {/* ── 持仓详情区（定期披露口径） ─────────────── */}
          <Card title="持仓详情（定期披露）">
            {holdingsQ.isError ? (
              <div className="px-3 py-3 text-xs text-danger">加载失败：{errText(holdingsQ.error)}</div>
            ) : holdingsQ.isPending ? (
              <div className="flex h-24 items-center justify-center gap-2 text-xs text-muted">
                <Loader2 className="h-4 w-4 animate-spin" />加载中…
              </div>
            ) : holdingsQ.data?.degraded || !holdingsQ.data?.holdings ? (
              <div className="px-3 py-3">
                {holdingsQ.data?.degraded && (
                  <div className="mb-2 flex items-start gap-2 text-xs text-warning">
                    <AlertTriangle className="mt-px h-3.5 w-3.5 shrink-0" />
                    <span>数据降级{holdingsQ.data.note ? `：${holdingsQ.data.note}` : ''}</span>
                  </div>
                )}
                <EmptyState
                  icon={PieChart}
                  title="暂无披露持仓"
                  hint={holdingsQ.data?.note ?? '该基金暂无定期披露重仓股'}
                />
              </div>
            ) : (
              (() => {
                const h = holdingsQ.data.holdings
                return (
                  <div>
                    <div className="flex flex-wrap gap-x-4 gap-y-1 px-3 pb-2 text-[10px] text-muted">
                      <span>股票仓位 {fmtPctPoints(h.total_stock_ratio_pct)}</span>
                      <span>主要行业 {h.main_industry ?? '—'}</span>
                      <span>集中度 {fmtRatioPct(h.concentration_ratio)}</span>
                      <span>披露期 {fmtDate(h.publish_date_ms)}</span>
                      <span className="text-muted/60">定期披露口径，非实时组合</span>
                    </div>
                    <table className="w-full text-xs">
                      <thead>
                        <tr className="border-b border-border text-left text-[10px] text-muted">
                          <th className="px-3 py-1.5 font-normal">#</th>
                          <th className="px-2 py-1.5 font-normal">股票</th>
                          <th className="px-2 py-1.5 text-right font-normal">占净值比</th>
                          <th className="px-2 py-1.5 text-right font-normal">市值占比</th>
                          <th className="px-3 py-1.5 text-right font-normal">本期变动</th>
                        </tr>
                      </thead>
                      <tbody>
                        {h.rows.slice(0, 15).map((row, i) => (
                          <tr key={`${row.stock_name}-${i}`} className="border-b border-border/50">
                            <td className="px-3 py-1.5 font-mono text-muted">{i + 1}</td>
                            <td className="px-2 py-1.5">
                              <div className="text-foreground">{row.stock_name}</div>
                              {row.thscode && <div className="font-mono text-[10px] text-muted">{row.thscode}</div>}
                            </td>
                            <td className="px-2 py-1.5 text-right font-mono">{fmtPctPoints(row.hold_ratio)}</td>
                            <td className="px-2 py-1.5 text-right font-mono">{fmtPctPoints(row.security_market_value_rate_pct)}</td>
                            <td className="px-3 py-1.5 text-right font-mono" style={{ color: pctColor(row.period_increase_rate_pct) }}>
                              {fmtPctPoints(row.period_increase_rate_pct)}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                    {h.rows.length > 15 && (
                      <div className="px-3 py-1.5 text-[10px] text-muted">仅显示前 15 条，共 {h.rows.length} 条</div>
                    )}
                  </div>
                )
              })()
            )}
          </Card>

          {/* ── 场内快照区（红涨绿跌） ───────────────── */}
          <Card title="场内快照（ETF/LOF）">
            {snapshotQ.isError ? (
              <div className="px-3 py-3 text-xs text-danger">加载失败：{errText(snapshotQ.error)}</div>
            ) : snapshotQ.isPending ? (
              <div className="flex h-32 items-center justify-center gap-2 text-xs text-muted">
                <Loader2 className="h-4 w-4 animate-spin" />加载中…
              </div>
            ) : snapshotQ.data?.degraded || !snapshot ? (
              <div className="px-3 py-3">
                {snapshotQ.data?.degraded && (
                  <div className="mb-2 flex items-start gap-2 text-xs text-warning">
                    <AlertTriangle className="mt-px h-3.5 w-3.5 shrink-0" />
                    <span>数据降级{snapshotQ.data.note ? `：${snapshotQ.data.note}` : ''}</span>
                  </div>
                )}
                <EmptyState
                  icon={PieChart}
                  title="暂无场内快照"
                  hint={snapshotQ.data?.note ?? '场外基金无交易所实时行情（如需场外基金请只看净值）'}
                />
              </div>
            ) : (
              <>
                <div className="flex items-end justify-between px-3 py-3">
                  <div>
                    <div className="font-mono text-2xl font-semibold" style={{ color: pctColor(snapshot.price_change_ratio_pct) }}>
                      {fmtNum(snapshot.last_price, 3)}
                    </div>
                    <div className="mt-0.5 font-mono text-xs" style={{ color: pctColor(snapshot.price_change_ratio_pct) }}>
                      {snapshot.price_change != null ? `${snapshot.price_change > 0 ? '+' : ''}${snapshot.price_change.toFixed(3)}` : '—'}
                      {' '}
                      {fmtPctPoints(snapshot.price_change_ratio_pct)}
                    </div>
                  </div>
                  <div className="text-right text-[10px] leading-relaxed text-muted">
                    <div>昨收 {fmtNum(snapshot.prev_price, 3)}</div>
                    <div>换手 {fmtPctPoints(snapshot.turnover_ratio_pct)}</div>
                  </div>
                </div>
                <Row label="今开" value={fmtNum(snapshot.open_price, 3)} />
                <Row label="最高" value={fmtNum(snapshot.high_price, 3)} />
                <Row label="最低" value={fmtNum(snapshot.low_price, 3)} />
                <Row label="成交量" value={fmtBig(snapshot.volume)} />
                <Row label="成交额" value={fmtBig(snapshot.turnover == null ? null : Math.round(snapshot.turnover))} />
              </>
            )}
          </Card>

          {/* ── 净值历史列表 ───────────────────────── */}
          <Card title={`净值历史（近 ${navQ.data?.points?.length ?? 0} 个净值点，最新在前）`}>
            {navQ.isError ? (
              <div className="px-3 py-3 text-xs text-danger">加载失败：{errText(navQ.error)}</div>
            ) : navQ.isPending ? (
              <div className="flex h-40 items-center justify-center gap-2 text-xs text-muted">
                <Loader2 className="h-4 w-4 animate-spin" />加载中…
              </div>
            ) : navQ.data?.degraded || navPoints.length === 0 ? (
              <div className="px-3 py-3">
                {navQ.data?.degraded && (
                  <div className="mb-2 flex items-start gap-2 text-xs text-warning">
                    <AlertTriangle className="mt-px h-3.5 w-3.5 shrink-0" />
                    <span>数据降级{navQ.data.note ? `：${navQ.data.note}` : ''}</span>
                  </div>
                )}
                <EmptyState icon={PieChart} title="暂无净值数据" hint={navQ.data?.note ?? undefined} />
              </div>
            ) : (
              <div className="max-h-72 overflow-y-auto">
                <table className="w-full text-left font-mono text-[11px]">
                  <thead className="sticky top-0 bg-surface text-[10px] text-muted">
                    <tr>
                      <th className="px-3 py-1.5 font-normal">净值日期</th>
                      <th className="px-3 py-1.5 text-right font-normal">单位净值</th>
                      <th className="px-3 py-1.5 text-right font-normal">累计净值</th>
                    </tr>
                  </thead>
                  <tbody>
                    {navPoints.map(p => (
                      <tr key={p.nav_date} className="border-t border-border/40">
                        <td className="px-3 py-1.5 text-secondary">{p.nav_date}</td>
                        <td className="px-3 py-1.5 text-right text-foreground">{fmtNum(p.unit_nav, 4)}</td>
                        <td className="px-3 py-1.5 text-right text-foreground">{fmtNum(p.adj_nav, 4)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </Card>
        </div>
      </div>
    </div>
  )
}
