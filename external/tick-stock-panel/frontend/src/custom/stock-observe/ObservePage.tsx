// 策略观察扩展页（票 M4-10）—— 三视图：
//   ① 注册策略列表（启停 POST pause/resume / 注销 DELETE）
//   ② 模拟净值曲线（/equity，ECharts 复用上游 useECharts + useChartTheme）
//   ③ 当前模拟持仓（/positions）+ 信号流水表（/signals，含 direction/detail）
// 数据走本仓 /api/track/*（票 M4-09 COLA 端点族，经 ./api.ts 解包 SingleResponse）。
// 错误边界由 ExtensionBoundary 天然隔离；fetch / COLA success=false 的 UI 态分区呈现。
import { useMemo, useRef, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Pause, Play, Radar, RefreshCw, Trash2 } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { toast } from '@/components/Toast'
import { fmtBigNum, fmtDate, fmtPct, fmtPrice } from '@/lib/format'
import { cn } from '@/lib/cn'
import { EquityCurveChart } from './EquityCurveChart'
import {
  TrackApiError,
  detailNumber,
  detailText,
  trackApi,
  trackQK,
  type TrackRegistrationStatus,
  type TrackSignal,
} from './api'

type EquityRange = '30' | '90' | 'all'
type SignalLimit = 50 | 100 | 200

function isoDaysAgo(days: number): string {
  const d = new Date()
  d.setDate(d.getDate() - days)
  return d.toISOString().slice(0, 10)
}

/** 统一错误文案：COLA errCode 附注 + 兜底 */
function errText(err: unknown): string {
  if (err instanceof TrackApiError) {
    return err.code ? `${err.message}（${err.code}）` : err.message
  }
  return err instanceof Error ? err.message : String(err)
}

function SectionCard({ title, extra, children }: {
  title: React.ReactNode
  extra?: React.ReactNode
  children: React.ReactNode
}) {
  return (
    <section className="overflow-hidden rounded-xl border border-border bg-surface/40 shadow-sm">
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border/60 px-3 py-2">
        <h2 className="text-xs font-semibold text-foreground">{title}</h2>
        {extra}
      </div>
      {children}
    </section>
  )
}

function QueryErrorBox({ message, onRetry }: { message: string; onRetry: () => void }) {
  return (
    <div className="flex items-center justify-between gap-3 px-3 py-2.5">
      <div className="min-w-0 truncate text-xs text-danger">加载失败：{message}</div>
      <button
        type="button"
        onClick={onRetry}
        className="inline-flex h-7 shrink-0 items-center gap-1 rounded-btn border border-border px-2 text-[11px] text-secondary hover:bg-elevated cursor-pointer"
      >
        <RefreshCw className="h-3 w-3" />重试
      </button>
    </div>
  )
}

function StatusBadge({ status }: { status: TrackRegistrationStatus }) {
  const active = status === 'ACTIVE'
  return (
    <span
      className={cn(
        'inline-flex items-center gap-1 whitespace-nowrap rounded-full border px-1.5 py-px text-[10px] font-medium',
        active ? 'border-accent/40 bg-accent/10 text-accent' : 'border-warning/30 bg-warning/10 text-warning',
      )}
    >
      <span className={cn('h-1.5 w-1.5 rounded-full', active ? 'bg-accent' : 'bg-warning')} />
      {active ? '运行中' : '已暂停'}
    </span>
  )
}

function DirectionBadge({ direction }: { direction: TrackSignal['direction'] }) {
  const buy = direction === 'BUY'
  return (
    <span
      className={cn(
        'inline-flex whitespace-nowrap rounded-full border px-1.5 py-px text-[10px] font-medium',
        buy ? 'border-bull/30 bg-bull/10 text-bull' : 'border-bear/30 bg-bear/10 text-bear',
      )}
    >
      {buy ? '买入' : '卖出'}
    </span>
  )
}

/** 摘要指标格（数值 + 标签），风格对齐 MiningWorkbench 统计格 */
function StatCell({ label, value, valueClass }: { label: string; value: string; valueClass?: string }) {
  return (
    <div className="min-w-[88px] px-2 py-1.5">
      <div className="text-[9px] text-muted">{label}</div>
      <div className={cn('mt-0.5 font-mono text-[11px] font-semibold text-foreground', valueClass)}>{value}</div>
    </div>
  )
}

const th = 'border-b border-border/60 bg-surface/60 px-2.5 py-1.5 text-left text-[10px] font-medium uppercase tracking-wide text-muted'
const td = 'border-b border-border/40 px-2.5 py-1.5 align-middle'

export function ObservePage() {
  const qc = useQueryClient()
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const [range, setRange] = useState<EquityRange>('all')
  const [signalLimit, setSignalLimit] = useState<SignalLimit>(100)
  // 注销二次确认（首次点击进确认态，3 秒复位——Lots/Monitor 同款）
  const [confirmDeleteId, setConfirmDeleteId] = useState<number | null>(null)
  const confirmTimer = useRef<ReturnType<typeof setTimeout> | null>(null)

  // ── ① 注册策略列表 ──────────────────────────────────────────
  const registrationsQ = useQuery({
    queryKey: trackQK.registrations,
    queryFn: trackApi.listRegistrations,
  })
  const registrations = useMemo(() => registrationsQ.data ?? [], [registrationsQ.data])
  // 默认选中 id 升序首条；选中项被注销后自动回落
  const activeId = selectedId != null && registrations.some(r => r.id === selectedId)
    ? selectedId
    : registrations[0]?.id ?? null
  const active = registrations.find(r => r.id === activeId) ?? null

  // ── ② 净值曲线 / ③ 持仓 + 信号（随选中注册联动） ─────────────
  const equityFrom = range === 'all' ? null : isoDaysAgo(range === '30' ? 30 : 90)
  const equityQ = useQuery({
    queryKey: trackQK.equity(activeId, equityFrom),
    queryFn: () => trackApi.equityCurve(activeId!, { from: equityFrom }),
    enabled: activeId != null,
  })
  const positionsQ = useQuery({
    queryKey: trackQK.positions(activeId),
    queryFn: () => trackApi.positions(activeId!),
    enabled: activeId != null,
  })
  const signalsQ = useQuery({
    queryKey: trackQK.signals(activeId, signalLimit),
    queryFn: () => trackApi.signals(activeId!, { limit: signalLimit }),
    enabled: activeId != null,
  })

  // ── 操作：启停 / 注销（成功后整扩展失效刷新） ────────────────
  const invalidateAll = () => qc.invalidateQueries({ queryKey: trackQK.root })
  const pause = useMutation({
    mutationFn: trackApi.pauseRegistration,
    onSuccess: () => {
      invalidateAll()
      toast('已暂停跟踪（盘后回调停跑）', 'success')
    },
    onError: err => toast(errText(err)),
  })
  const resume = useMutation({
    mutationFn: trackApi.resumeRegistration,
    onSuccess: () => {
      invalidateAll()
      toast('已恢复跟踪', 'success')
    },
    onError: err => toast(errText(err)),
  })
  const del = useMutation({
    mutationFn: trackApi.deleteRegistration,
    onSuccess: () => {
      invalidateAll()
      setConfirmDeleteId(null)
      toast('已注销（模拟记账与信号一并清除）', 'success')
    },
    onError: err => toast(errText(err)),
  })
  const anyPending = pause.isPending || resume.isPending || del.isPending

  const handleClickDelete = (id: number) => {
    if (confirmDeleteId === id) {
      if (confirmTimer.current) clearTimeout(confirmTimer.current)
      setConfirmDeleteId(null)
      del.mutate(id)
    } else {
      setConfirmDeleteId(id)
      if (confirmTimer.current) clearTimeout(confirmTimer.current)
      confirmTimer.current = setTimeout(() => setConfirmDeleteId(null), 3000)
    }
  }

  // ── 派生：净值摘要 / 持仓 / 信号 ────────────────────────────
  const points = equityQ.data?.points ?? []
  const firstValue = points[0]?.value ?? null
  const lastPoint = points.length > 0 ? points[points.length - 1] : null
  const rangeReturn = firstValue != null && lastPoint != null && firstValue !== 0
    ? (lastPoint.value - firstValue) / firstValue
    : null
  const positions = positionsQ.data?.positions ?? []
  const positionsEquity = positionsQ.data?.equity ?? null
  const signals = signalsQ.data?.signals ?? []

  return (
    <div>
      <PageHeader
        title="策略观察"
        subtitle="注册策略模拟跟踪 —— 净值 / 持仓 / 信号流水（盘后管道记账）"
        right={
          <button
            type="button"
            onClick={() => invalidateAll()}
            className="inline-flex h-8 items-center gap-1.5 rounded-btn border border-border px-2.5 text-xs text-secondary hover:bg-elevated hover:text-foreground transition-colors cursor-pointer"
          >
            <RefreshCw className="h-3.5 w-3.5" />刷新
          </button>
        }
      />
      <div className="px-5 py-4">
        <div className="mx-auto max-w-6xl space-y-4">
          {/* ── 视图一：注册策略列表 ── */}
          {registrationsQ.isLoading ? (
            <div className="rounded-xl border border-dashed border-border px-6 py-12 text-center text-xs text-muted">加载中…</div>
          ) : registrationsQ.isError ? (
            <SectionCard title="注册策略">
              <QueryErrorBox message={errText(registrationsQ.error)} onRetry={() => registrationsQ.refetch()} />
            </SectionCard>
          ) : registrations.length === 0 ? (
            <div className="rounded-xl border border-dashed border-border">
              <EmptyState
                icon={Radar}
                title="暂无注册策略"
                hint="注册跟踪（记账非告警）由 POST /api/track/registrations 创建；注册后随盘后管道生成模拟净值与信号流水。"
              />
            </div>
          ) : (
            <SectionCard
              title={`注册策略（${registrations.length}）`}
              extra={<span className="text-[10px] text-muted">每用户上限 20 条 · 盘后回调增量记账</span>}
            >
              <div className="overflow-x-auto">
                <table className="w-full min-w-[720px] text-xs">
                  <thead>
                    <tr>
                      <th className={th}>ID</th>
                      <th className={th}>策略</th>
                      <th className={th}>状态</th>
                      <th className={th}>入场 / 出场</th>
                      <th className={th}>标的</th>
                      <th className={th}>起始日</th>
                      <th className={th}>注册于</th>
                      <th className={cn(th, 'text-right')}>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {registrations.map(r => {
                      const paused = r.status !== 'ACTIVE'
                      const entry = r.params?.entry_strategies?.join(' / ') ?? null
                      const exit = r.params?.exit_strategies?.join(' / ') ?? null
                      const symbols = r.params?.symbols
                      return (
                        <tr
                          key={r.id}
                          onClick={() => setSelectedId(r.id)}
                          className={cn(
                            'cursor-pointer transition-colors hover:bg-elevated/60',
                            activeId === r.id ? 'bg-accent/5' : '',
                          )}
                        >
                          <td className={cn(td, 'font-mono text-[11px] text-muted')}>{r.id}</td>
                          <td className={cn(td, 'font-medium text-foreground')}>
                            <span className="flex items-center gap-1.5">
                              <span className="truncate">{r.strategy_ref}</span>
                              {r.params_broken && (
                                <span className="shrink-0 rounded-full border border-danger/30 bg-danger/10 px-1.5 py-px text-[9px] font-medium text-danger">
                                  快照损坏
                                </span>
                              )}
                            </span>
                          </td>
                          <td className={td}><StatusBadge status={r.status} /></td>
                          <td className={cn(td, 'text-[11px] text-secondary')}>
                            {r.params == null
                              ? '—'
                              : `${entry || '—'} / ${exit || '—'}`}
                          </td>
                          <td className={cn(td, 'max-w-[180px] truncate text-[11px] text-secondary')} title={symbols?.join('、')}>
                            {symbols && symbols.length > 0 ? symbols.join('、') : '全市场'}
                          </td>
                          <td className={cn(td, 'font-mono text-[11px] text-secondary')}>
                            {r.params?.start_date ?? fmtDate(r.created_at)}
                          </td>
                          <td className={cn(td, 'font-mono text-[11px] text-muted')}>{fmtDate(r.created_at)}</td>
                          <td className={cn(td, 'text-right')}>
                            <span className="inline-flex items-center justify-end gap-1.5">
                              <button
                                type="button"
                                disabled={anyPending}
                                onClick={e => {
                                  e.stopPropagation()
                                  if (paused) resume.mutate(r.id)
                                  else pause.mutate(r.id)
                                }}
                                title={paused ? '恢复盘后回调记账' : '暂停盘后回调记账'}
                                className="inline-flex h-6 items-center gap-1 rounded-btn border border-border px-1.5 text-[10px] text-secondary hover:bg-elevated disabled:cursor-not-allowed disabled:opacity-50 cursor-pointer"
                              >
                                {paused ? <Play className="h-3 w-3" /> : <Pause className="h-3 w-3" />}
                                {paused ? '恢复' : '暂停'}
                              </button>
                              <button
                                type="button"
                                disabled={anyPending}
                                onClick={e => {
                                  e.stopPropagation()
                                  handleClickDelete(r.id)
                                }}
                                title="注销并级联清除记账数据"
                                className={cn(
                                  'inline-flex h-6 items-center gap-1 rounded-btn border px-1.5 text-[10px] disabled:cursor-not-allowed disabled:opacity-50 cursor-pointer',
                                  confirmDeleteId === r.id
                                    ? 'border-danger/40 bg-danger/10 text-danger'
                                    : 'border-border text-secondary hover:bg-elevated',
                                )}
                              >
                                <Trash2 className="h-3 w-3" />
                                {confirmDeleteId === r.id ? '确认注销' : '注销'}
                              </button>
                            </span>
                          </td>
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
              </div>
            </SectionCard>
          )}

          {active == null ? null : (
            <>
              {/* ── 视图二：模拟净值曲线 ── */}
              <SectionCard
                title={<>模拟净值 · #{active.id} {active.strategy_ref}</>}
                extra={
                  <span className="flex items-center gap-1">
                    {([['30', '近30日'], ['90', '近90日'], ['all', '全部']] as const).map(([key, label]) => (
                      <button
                        key={key}
                        type="button"
                        onClick={() => setRange(key)}
                        className={cn(
                          'h-7 rounded-btn border px-2 text-[11px] transition-colors cursor-pointer',
                          range === key
                            ? 'border-accent/40 bg-accent/10 text-accent'
                            : 'border-border text-secondary hover:bg-elevated',
                        )}
                      >
                        {label}
                      </button>
                    ))}
                  </span>
                }
              >
                {equityQ.isError ? (
                  <QueryErrorBox message={errText(equityQ.error)} onRetry={() => equityQ.refetch()} />
                ) : equityQ.isLoading ? (
                  <div className="px-6 py-12 text-center text-xs text-muted">加载中…</div>
                ) : points.length === 0 ? (
                  <div className="min-h-[220px]">
                    <EmptyState
                      title="暂无净值数据"
                      hint={`注册 #${active.id} 尚无记账点：注册后首个交易日盘后管道回调时生成（暂停状态不记账）。`}
                    />
                  </div>
                ) : (
                  <>
                    <div className="flex flex-wrap items-stretch gap-px border-b border-border/60 bg-border">
                      <StatCell label="最新净值" value={fmtPrice(lastPoint?.value ?? null)} />
                      <StatCell
                        label="区间收益"
                        value={fmtPct(rangeReturn)}
                        valueClass={rangeReturn != null ? (rangeReturn > 0 ? 'text-bull' : rangeReturn < 0 ? 'text-bear' : '') : ''}
                      />
                      <StatCell label="现金" value={fmtBigNum(lastPoint?.cash ?? null)} />
                      <StatCell label="持仓只数" value={lastPoint?.positions != null ? String(lastPoint.positions) : '—'} />
                      <StatCell label="仓位" value={fmtPct(lastPoint?.exposure ?? null)} />
                      <StatCell label="记账点" value={String(points.length)} />
                    </div>
                    <EquityCurveChart points={points} />
                  </>
                )}
              </SectionCard>

              {/* ── 视图三：当前模拟持仓 + 信号流水 ── */}
              <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
                <SectionCard
                  title={<>当前模拟持仓 · 截至 {positionsQ.data?.as_of ? fmtDate(positionsQ.data.as_of) : '—'}</>}
                >
                  {positionsQ.isError ? (
                    <QueryErrorBox message={errText(positionsQ.error)} onRetry={() => positionsQ.refetch()} />
                  ) : positionsQ.isLoading ? (
                    <div className="px-6 py-10 text-center text-xs text-muted">加载中…</div>
                  ) : positionsQ.data?.as_of == null ? (
                    <div className="min-h-[180px]">
                      <EmptyState title="暂无记账" hint="该注册还没有任何交易日记账点（未到起始日或盘后管道尚未回调）。" />
                    </div>
                  ) : positions.length === 0 ? (
                    <div className="min-h-[180px]">
                      <EmptyState title="空仓" hint={`最新记账日（${fmtDate(positionsQ.data.as_of)}）无模拟持仓。`} />
                    </div>
                  ) : (
                    <>
                      <div className="flex flex-wrap items-stretch gap-px border-b border-border/60 bg-border">
                        <StatCell label="净值" value={fmtPrice(positionsEquity?.value ?? null)} />
                        <StatCell label="现金" value={fmtBigNum(positionsEquity?.cash ?? null)} />
                        <StatCell label="持仓市值占比" value={fmtPct(positionsEquity?.exposure ?? null)} />
                      </div>
                      <div className="overflow-x-auto">
                        <table className="w-full min-w-[420px] text-xs">
                          <thead>
                            <tr>
                              <th className={th}>标的</th>
                              <th className={th}>入场日</th>
                              <th className={cn(th, 'text-right')}>入场价</th>
                              <th className={cn(th, 'text-right')}>股数</th>
                              <th className={cn(th, 'text-right')}>市值</th>
                              <th className={cn(th, 'text-right')}>持有</th>
                            </tr>
                          </thead>
                          <tbody>
                            {positions.map(p => (
                              <tr key={p.symbol}>
                                <td className={cn(td, 'font-medium text-foreground')}>
                                  {p.symbol}
                                  {p.name && <span className="ml-1 text-[10px] text-muted">{p.name}</span>}
                                </td>
                                <td className={cn(td, 'font-mono text-[11px] text-secondary')}>{p.entry_date}</td>
                                <td className={cn(td, 'text-right font-mono text-[11px] text-secondary')}>{fmtPrice(p.entry_price)}</td>
                                <td className={cn(td, 'text-right font-mono text-[11px] text-secondary')}>{fmtBigNum(p.shares)}</td>
                                <td className={cn(td, 'text-right font-mono text-[11px] text-secondary')}>{fmtBigNum(p.entry_value)}</td>
                                <td className={cn(td, 'text-right font-mono text-[11px] text-muted')}>{p.hold_days}日</td>
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      </div>
                    </>
                  )}
                </SectionCard>

                <SectionCard
                  title="信号流水"
                  extra={
                    <select
                      value={signalLimit}
                      onChange={e => setSignalLimit(Number(e.target.value) as SignalLimit)}
                      className="h-7 rounded-btn border border-border bg-transparent px-1.5 text-[11px] text-secondary cursor-pointer"
                      title="条数上限"
                    >
                      <option value={50}>50 条</option>
                      <option value={100}>100 条</option>
                      <option value={200}>200 条</option>
                    </select>
                  }
                >
                  {signalsQ.isError ? (
                    <QueryErrorBox message={errText(signalsQ.error)} onRetry={() => signalsQ.refetch()} />
                  ) : signalsQ.isLoading ? (
                    <div className="px-6 py-10 text-center text-xs text-muted">加载中…</div>
                  ) : signals.length === 0 ? (
                    <div className="min-h-[180px]">
                      <EmptyState title="暂无信号" hint="区间内没有产生买卖信号（零成交，净值为初始资金平点）。" />
                    </div>
                  ) : (
                    <div className="max-h-[360px] overflow-auto">
                      <table className="w-full min-w-[460px] text-xs">
                        <thead className="sticky top-0 z-10">
                          <tr>
                            <th className={th}>日期</th>
                            <th className={th}>标的</th>
                            <th className={th}>方向</th>
                            <th className={cn(th, 'text-right')}>价格</th>
                            <th className={cn(th, 'text-right')}>股数</th>
                            <th className={cn(th, 'text-right')}>金额</th>
                            <th className={cn(th, 'text-right')}>盈亏</th>
                            <th className={th}>备注</th>
                          </tr>
                        </thead>
                        <tbody>
                          {signals.map(s => {
                            const isSell = s.direction === 'SELL'
                            const pnlPct = detailNumber(s.detail, 'pnl_pct')
                            const name = detailText(s.detail, 'name')
                            const reason = detailText(s.detail, 'reason')
                            const score = detailNumber(s.detail, 'score')
                            return (
                              <tr key={s.id}>
                                <td className={cn(td, 'whitespace-nowrap font-mono text-[11px] text-secondary')}>{s.trade_date}</td>
                                <td className={cn(td, 'font-medium text-foreground')}>
                                  {s.symbol}
                                  {name && <span className="ml-1 text-[10px] text-muted">{name}</span>}
                                </td>
                                <td className={td}><DirectionBadge direction={s.direction} /></td>
                                <td className={cn(td, 'text-right font-mono text-[11px] text-secondary')}>
                                  {fmtPrice(detailNumber(s.detail, 'price'))}
                                </td>
                                <td className={cn(td, 'text-right font-mono text-[11px] text-secondary')}>
                                  {fmtBigNum(detailNumber(s.detail, 'shares'))}
                                </td>
                                <td className={cn(td, 'text-right font-mono text-[11px] text-secondary')}>
                                  {fmtBigNum(detailNumber(s.detail, 'value'))}
                                </td>
                                <td className={cn(td, 'text-right font-mono text-[11px]', pnlPct != null ? (pnlPct > 0 ? 'text-bull' : pnlPct < 0 ? 'text-bear' : 'text-muted') : 'text-muted')}>
                                  {isSell ? fmtPct(pnlPct) : '—'}
                                </td>
                                <td className={cn(td, 'max-w-[140px] truncate text-[11px] text-muted')} title={reason ?? undefined}>
                                  {isSell ? reason ?? '—' : score != null ? `评分 ${fmtPrice(score)}` : '—'}
                                </td>
                              </tr>
                            )
                          })}
                        </tbody>
                      </table>
                    </div>
                  )}
                </SectionCard>
              </div>
            </>
          )}
        </div>
      </div>
    </div>
  )
}
