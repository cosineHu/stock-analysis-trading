import { useCallback, useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { DotLoading, Popup, PullToRefresh } from 'antd-mobile'
import { trackApi } from '../api/monitor'
import type { TrackEquityPoint, TrackRegistration, TrackSignal } from '../api/monitor'

// 策略观察页（票 M9-03，占位注释原标注票05 提前填实）：/api/track/registrations
// 注册跟踪列表（COLA 信封已由 client.ts 解包）+ 点按弹出运行详情 Popup
// （净值序列 / 当前持仓 / 信号流水三个轻量观测端点并行拉取）。
//
// 列表 VO 无运行摘要字段（仅 created_at/updated_at + status）→「最近运行」
// 摘要在详情内以 positions.as_of / equity 末点呈现；列表层如实只给状态+快照摘要。

// ───────────────────────────────── 共用小组件（与 AlertsPage 同语义，独立轻副本）

type Tone = 'green' | 'gray' | 'red' | 'amber' | 'sky'

const TONE_CLASS: Record<Tone, string> = {
  green: 'border-emerald-500/30 bg-emerald-500/15 text-emerald-400',
  gray: 'border-slate-500/30 bg-slate-500/15 text-slate-400',
  red: 'border-rose-500/30 bg-rose-500/15 text-rose-400',
  amber: 'border-amber-500/30 bg-amber-500/15 text-amber-400',
  sky: 'border-sky-500/30 bg-sky-500/15 text-sky-400',
}

/** 状态徽标（色语义：运行绿、停用灰、失败红） */
function Badge({ tone, children }: { tone: Tone; children: ReactNode }) {
  return (
    <span
      className={`inline-flex shrink-0 items-center rounded border px-1.5 py-0.5 text-[10px] leading-none ${TONE_CLASS[tone]}`}
    >
      {children}
    </span>
  )
}

function statusBadge(status: string) {
  if (status === 'ACTIVE') return <Badge tone="green">运行中</Badge>
  if (status === 'PAUSED') return <Badge tone="gray">已暂停</Badge>
  return <Badge tone="amber">{status}</Badge>
}

function fmtIso(iso?: string | null): string {
  if (!iso) return '—'
  const ms = Date.parse(iso)
  if (!Number.isFinite(ms)) return iso
  const d = new Date(ms)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}

function errText(e: unknown): string {
  return e instanceof Error ? e.message : '加载失败'
}

function fmtNum(n: number): string {
  return Number.isInteger(n) ? String(n) : n.toFixed(2)
}

// ───────────────────────────────── 运行详情

function Sparkline({ points }: { points: TrackEquityPoint[] }) {
  const tail = points.slice(-90).map(p => p.value).filter(v => typeof v === 'number')
  if (tail.length < 2) return null
  const min = Math.min(...tail)
  const max = Math.max(...tail)
  const span = max - min || 1
  const w = 100
  const h = 28
  const coords = tail
    .map((v, i) => `${((i / (tail.length - 1)) * w).toFixed(2)},${(h - ((v - min) / span) * h).toFixed(2)}`)
    .join(' ')
  return (
    <svg viewBox={`0 0 ${w} ${h}`} preserveAspectRatio="none" className="h-8 w-full">
      <polyline points={coords} fill="none" stroke="#34d399" strokeWidth="1.5" />
    </svg>
  )
}

function SignalRow({ signal }: { signal: TrackSignal }) {
  const buy = signal.direction === 'BUY'
  const reason = typeof signal.detail?.reason === 'string' ? signal.detail.reason : ''
  return (
    <div className="flex items-center justify-between gap-2 py-1.5">
      <div className="flex min-w-0 items-center gap-2">
        <Badge tone={buy ? 'red' : 'green'}>{buy ? '买入' : signal.direction === 'SELL' ? '卖出' : signal.direction}</Badge>
        <span className="truncate text-xs text-slate-200">{signal.symbol}</span>
        {reason && <span className="truncate text-[10px] text-slate-500">{reason}</span>}
      </div>
      <span className="shrink-0 text-[10px] text-slate-600">{signal.trade_date}</span>
    </div>
  )
}

export function DetailPopup({ reg, onClose }: { reg: TrackRegistration | null; onClose: () => void }) {
  const [detail, setDetail] = useState<{
    asOf: string | null
    positionsCount: number
    positions: { symbol?: string; entry_date?: string; shares?: number }[]
    points: TrackEquityPoint[]
    returnPct: number | null
    signals: TrackSignal[]
  } | null>(null)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const requestEpoch = useRef(0)

  const load = useCallback(async (id: number) => {
    const request = ++requestEpoch.current
    setLoading(true)
    setError(null)
    setDetail(null)
    try {
      // 三个观测端点并行（任一失败整体报错；无记账端点回空态而非报错）
      const [equity, positions, signals] = await Promise.all([
        trackApi.equity(id),
        trackApi.positions(id),
        trackApi.signals(id, 20),
      ])
      if (request !== requestEpoch.current) return
      const pts = equity.points
      const first = pts[0]?.value
      const last = pts[pts.length - 1]?.value
      setDetail({
        asOf: positions.as_of,
        positionsCount: positions.positions_count,
        positions: positions.positions,
        points: pts,
        returnPct: typeof first === 'number' && typeof last === 'number' && first > 0
          ? (last / first - 1) * 100
          : null,
        signals: signals.signals,
      })
    } catch (e) {
      if (request === requestEpoch.current) setError(errText(e))
    } finally {
      if (request === requestEpoch.current) setLoading(false)
    }
  }, [])

  const registrationId = reg?.id
  useEffect(() => {
    if (registrationId === undefined) return
    void load(registrationId)
  }, [registrationId, load])

  return (
    <Popup
      visible={reg !== null}
      onMaskClick={onClose}
      bodyStyle={{
        background: '#0f172a',
        borderTopLeftRadius: 12,
        borderTopRightRadius: 12,
        maxHeight: '80vh',
        overflowY: 'auto',
        padding: 16,
      }}
    >
      {reg && (
        <div className="space-y-3 text-xs text-slate-300">
          <div className="flex items-center justify-between gap-2">
            <h2 className="truncate text-sm font-semibold text-slate-100">{reg.strategy_ref}</h2>
            {statusBadge(reg.status)}
          </div>
          {reg.params_broken && (
            <p className="rounded border border-rose-500/30 bg-rose-500/10 p-2 text-rose-300">
              参数快照损坏（外部脏写）：详情不可解析，执行面已拒绝运行
            </p>
          )}

          {loading && (
            <div className="flex items-center justify-center gap-2 py-6 text-slate-500">
              <DotLoading color="primary" /> 加载运行详情…
            </div>
          )}
          {error && (
            <button
              type="button"
              onClick={() => void load(reg.id)}
              className="w-full rounded border border-rose-500/30 bg-rose-500/10 p-2 text-rose-300"
            >
              {error} · 点按重试
            </button>
          )}

          {detail && (
            <>
              <div className="grid grid-cols-3 gap-2">
                <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-2 text-center">
                  <p className="text-[10px] text-slate-500">最近运行</p>
                  <p className="mt-0.5 text-xs font-medium text-slate-200">{detail.asOf ?? '暂无记账'}</p>
                </div>
                <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-2 text-center">
                  <p className="text-[10px] text-slate-500">当前持仓</p>
                  <p className="mt-0.5 text-xs font-medium text-slate-200">{detail.positionsCount} 只</p>
                </div>
                <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-2 text-center">
                  <p className="text-[10px] text-slate-500">累计收益</p>
                  <p className={`mt-0.5 text-xs font-medium ${detail.returnPct === null ? 'text-slate-500' : detail.returnPct >= 0 ? 'text-rose-400' : 'text-emerald-400'}`}>
                    {detail.returnPct === null ? '—' : `${detail.returnPct >= 0 ? '+' : ''}${detail.returnPct.toFixed(2)}%`}
                  </p>
                </div>
              </div>

              {detail.points.length > 1 && (
                <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-2">
                  <p className="text-[10px] text-slate-500">
                    净值曲线（{detail.points[0].date} ~ {detail.points[detail.points.length - 1].date}，末值 {fmtNum(detail.points[detail.points.length - 1].value)}）
                  </p>
                  <Sparkline points={detail.points} />
                </div>
              )}

              {detail.positions.length > 0 && (
                <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-2">
                  <p className="mb-1 text-[10px] text-slate-500">当前持仓（as_of {detail.asOf}）</p>
                  {detail.positions.map((p, i) => (
                    <div key={`${p.symbol ?? i}-${i}`} className="flex items-center justify-between gap-2 py-1">
                      <span className="text-xs text-slate-200">{p.symbol ?? '—'}</span>
                      <span className="text-[10px] text-slate-500">
                        {typeof p.shares === 'number' ? `${fmtNum(p.shares)} 股` : ''}
                        {p.entry_date ? ` · 建仓 ${p.entry_date}` : ''}
                      </span>
                    </div>
                  ))}
                </div>
              )}

              <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-2">
                <p className="mb-1 text-[10px] text-slate-500">
                  信号流水{detail.signals.length > 0 ? `（近 ${detail.signals.length} 条）` : ''}
                </p>
                {detail.signals.length === 0 ? (
                  <p className="py-2 text-center text-slate-600">暂无信号</p>
                ) : (
                  detail.signals.map(s => <SignalRow key={s.id} signal={s} />)
                )}
              </div>
            </>
          )}

          {!reg.params_broken && reg.params && (
            <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-2">
              <p className="mb-1 text-[10px] text-slate-500">参数快照</p>
              <div className="flex flex-wrap gap-1.5">
                {(reg.params.entry_strategies ?? []).map(s => (
                  <Badge key={`e-${s}`} tone="sky">入：{s}</Badge>
                ))}
                {(reg.params.exit_strategies ?? []).map(s => (
                  <Badge key={`x-${s}`} tone="amber">出：{s}</Badge>
                ))}
                {(reg.params.symbols ?? []).length > 0 && (
                  <Badge tone="gray">{(reg.params.symbols ?? []).length} 只标的</Badge>
                )}
                {reg.params.start_date && <Badge tone="gray">起始 {reg.params.start_date}</Badge>}
              </div>
            </div>
          )}
          <p className="text-[10px] text-slate-600">
            注册于 {fmtIso(reg.created_at)} · 更新于 {fmtIso(reg.updated_at)}
          </p>
        </div>
      )}
    </Popup>
  )
}

// ───────────────────────────────── 列表页

export default function TrackPage() {
  const [regs, setRegs] = useState<TrackRegistration[]>([])
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  const [detail, setDetail] = useState<TrackRegistration | null>(null)

  const load = useCallback(async () => {
    setLoading(true)
    setError(null)
    try {
      setRegs(await trackApi.listRegistrations())
    } catch (e) {
      setError(errText(e))
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  return (
    <>
      <PullToRefresh onRefresh={load}>
        <div className="space-y-2">
          {loading && regs.length === 0 && (
            <div className="flex items-center justify-center gap-2 py-8 text-xs text-slate-500">
              <DotLoading color="primary" /> 加载观察列表…
            </div>
          )}
          {error && (
            <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
              {error}（下拉重试）
            </div>
          )}
          {!loading && !error && regs.length === 0 && (
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-6 text-center text-xs text-slate-500">
              暂无注册跟踪 · 请在桌面端策略观察页注册后同步查看
            </div>
          )}
          {regs.map(reg => (
            <div
              key={reg.id}
              onClick={() => setDetail(reg)}
              className="cursor-pointer rounded-xl border border-slate-800 bg-slate-900/60 p-3 active:bg-slate-900"
            >
              <div className="flex items-center justify-between gap-2">
                <span className="truncate text-sm font-medium text-slate-100">{reg.strategy_ref}</span>
                {statusBadge(reg.status)}
              </div>
              {reg.params_broken ? (
                <p className="mt-1.5 text-[10px] text-rose-400">参数快照损坏 · 运行已拒绝</p>
              ) : (
                <div className="mt-1.5 flex flex-wrap items-center gap-1.5">
                  {(reg.params?.entry_strategies ?? []).slice(0, 2).map(s => (
                    <Badge key={`e-${s}`} tone="sky">入：{s}</Badge>
                  ))}
                  {(reg.params?.exit_strategies ?? []).slice(0, 2).map(s => (
                    <Badge key={`x-${s}`} tone="amber">出：{s}</Badge>
                  ))}
                  {(reg.params?.symbols ?? []).length > 0 && (
                    <span className="text-[10px] text-slate-500">
                      {(reg.params?.symbols ?? []).length} 只标的
                    </span>
                  )}
                </div>
              )}
              <p className="mt-1 text-[10px] text-slate-600">
                注册于 {fmtIso(reg.created_at)} · 点按看运行详情
              </p>
            </div>
          ))}
        </div>
      </PullToRefresh>
      <DetailPopup reg={detail} onClose={() => setDetail(null)} />
    </>
  )
}
