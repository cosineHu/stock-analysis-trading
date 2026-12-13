import { useEffect, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { SpinLoading } from 'antd-mobile'
import { ArrowLeft, History, Play } from 'lucide-react'
import { ApiError } from '../api/client'
import { readSseStream } from '../api/sseStream'
import {
  backtestApi,
  backtestQK,
  strategyStreamUrl,
  type BacktestResultPayload,
  type BacktestRunRow,
} from '../api/backtest'
import {
  DEFAULT_POLICY_INPUTS,
  type LaunchOptions,
  type PolicyId,
  type PositionSizing,
  type PriceBasis,
} from '../lib/backtestLaunch'

// 回测页（M14-P3 票）：策略回测的移动面——发起（authenticated fetch SSE
// /strategy/stream；服务端 launchStrategy 同参任务只跑一次）。断线后携带数字
// Last-Event-ID 续传，忽略重复/过期帧；关闭页面
// 仅 abort 本地读取、不取消任务 → 结果卡 → 历史 runs（V40 留痕，重启不丢）→ 详情。
//
// 红线：回测结果是历史模拟事实，不评分不排行不荐股；页脚免责行固定。
// 窄面声明：equity/drawdown 曲线数据有但移动端不渲染（桌面面可看全图），
// 不做假图表；cancel/benchmark 面不做（V1）。

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

function fmtTime(ms: number | null): string {
  if (!ms) return '—'
  const d = new Date(ms)
  return `${d.getMonth() + 1}/${d.getDate()} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

function fmtPct(v: unknown): string {
  const n = typeof v === 'number' ? v : Number(v)
  if (!Number.isFinite(n)) return '—'
  return `${n >= 0 ? '+' : ''}${(n * 100).toFixed(1)}%`
}

function fmtNum(v: unknown, digits = 2): string {
  const n = typeof v === 'number' ? v : Number(v)
  if (!Number.isFinite(n)) return '—'
  return n.toFixed(digits)
}

const STATUS_CLS: Record<string, string> = {
  SUCCEEDED: 'bg-emerald-500/15 text-emerald-400',
  FAILED: 'bg-rose-500/15 text-rose-400',
  CANCELLED: 'bg-slate-500/15 text-slate-400',
}

function statusLabel(s: string): string {
  const map: Record<string, string> = {
    SUCCEEDED: '完成',
    FAILED: '失败',
    CANCELLED: '已取消',
  }
  return map[s] ?? s
}

function Cell({ label, value, tone }: { label: string; value: string; tone?: string }) {
  return (
    <div className="rounded-lg bg-slate-800/30 px-2 py-1.5">
      <p className="text-[10px] text-slate-500">{label}</p>
      <p className={`font-mono text-[13px] ${tone ?? 'text-slate-200'}`}>{value}</p>
    </div>
  )
}

/** stats 键安全取数（jsonb 投影键全在，值类型运行时才知） */
function stat(metrics: Record<string, unknown> | null, key: string): unknown {
  return metrics?.[key]
}

// ── M16-P1/P2 细分诊断与基准族（结果卡扩展） ──────────────────────

const EXIT_REASON_LABEL: Record<string, string> = {
  signal: '信号卖出',
  stop_loss: '止损',
  take_profit: '止盈',
  trailing_stop: '移动止损',
  trailing_take_profit: '移动止盈',
  max_hold: '到期',
  end: '期末平仓',
}

interface ExitRow {
  reason: string
  count: number
  win_rate: number | null
  total_pnl_amount: number | null
  avg_pnl_pct: number | null
}

interface SegmentRow {
  peak_date: string
  trough_date: string
  recovery_date: string | null
  depth_pct: number | null
}

interface BenchMetrics {
  benchmark_return: number | null
  excess_return: number | null
  beta: number | null
  tracking_error: number | null
  information_ratio: number | null
  benchmark_coverage_days: number | null
}

/** 基准族指标块：缺失（null）一律显示 —，不补 0（样本不足如实）。 */
function BenchmarkBlock({ stats }: { stats: Record<string, unknown> }) {
  const bm = stats.benchmark_metrics as BenchMetrics | undefined
  if (!bm) return null
  const coverage = bm.benchmark_coverage_days
  const insufficient = bm.beta == null && bm.benchmark_return == null
  return (
    <div className="mt-2 border-t border-slate-800 pt-2">
      <p className="mb-1 text-[10px] text-slate-400">
        基准对照（上证指数）
        {coverage != null && <span className="ml-1 text-slate-600">· 对齐 {coverage} 日</span>}
        {insufficient && <span className="ml-1 text-amber-500">· 样本不足/未覆盖</span>}
      </p>
      <div className="grid grid-cols-4 gap-1.5">
        <Cell label="基准收益" value={fmtPct(bm.benchmark_return)} />
        <Cell label="超额" value={fmtPct(bm.excess_return)} />
        <Cell label="Beta" value={fmtNum(bm.beta)} />
        <Cell label="信息比率" value={fmtNum(bm.information_ratio)} />
      </div>
    </div>
  )
}

/** 交易细分诊断块：退出原因分解 + 最大连亏 + 回撤区间。 */
function DiagnosticsBlock({ stats }: { stats: Record<string, unknown> }) {
  const exits = (stats.exit_reason_stats as ExitRow[] | undefined) ?? []
  const maxLoss = stats.max_consecutive_loss as number | null | undefined
  const segments = (stats.drawdown_segments as SegmentRow[] | undefined) ?? []
  const periods = (stats.period_returns as { period: string; return_pct: number }[] | undefined) ?? []
  if (exits.length === 0 && segments.length === 0) return null
  return (
    <div className="mt-2 space-y-2 border-t border-slate-800 pt-2">
      {exits.length > 0 && (
        <div>
          <p className="mb-1 text-[10px] text-slate-400">
            退出原因分解
            {maxLoss != null && (
              <span className="ml-1 text-slate-600">· 最大连亏 {maxLoss} 笔</span>
            )}
          </p>
          <ul className="space-y-0.5">
            {exits.map(e => (
              <li key={e.reason} className="flex items-center justify-between text-[10px] text-slate-500">
                <span>{EXIT_REASON_LABEL[e.reason] ?? e.reason}</span>
                <span className="font-mono text-slate-400">
                  {e.count} 笔 · 胜率 {e.win_rate != null ? `${(e.win_rate * 100).toFixed(0)}%` : '—'}
                  {' · '}盈亏 {e.total_pnl_amount != null ? e.total_pnl_amount.toFixed(0) : '—'}
                </span>
              </li>
            ))}
          </ul>
        </div>
      )}
      {segments.length > 0 && (
        <div>
          <p className="mb-1 text-[10px] text-slate-400">回撤区间（前 3 段）</p>
          <ul className="space-y-0.5">
            {segments.slice(0, 3).map(s => (
              <li key={`${s.peak_date}-${s.trough_date}`} className="text-[10px] text-slate-500">
                <span className="font-mono">{s.peak_date} → {s.trough_date}</span>
                <span className="ml-1 text-rose-400">
                  {s.depth_pct != null ? `${(s.depth_pct * 100).toFixed(1)}%` : '—'}
                </span>
                <span className="ml-1 text-slate-600">
                  {s.recovery_date ? `恢复 ${s.recovery_date}` : '期末未恢复'}
                </span>
              </li>
            ))}
          </ul>
        </div>
      )}
      {periods.length > 0 && (
        <p className="text-[10px] text-slate-500">
          月度：
          {periods.slice(-4).map((p, i) => (
            <span key={p.period} className={i > 0 ? 'ml-1.5' : 'ml-1'}>
              <span className="text-slate-600">{p.period} </span>
              <span className={p.return_pct > 0 ? 'text-emerald-400' : 'text-rose-400'}>
                {p.return_pct > 0 ? '+' : ''}{(p.return_pct * 100).toFixed(1)}%
              </span>
            </span>
          ))}
        </p>
      )}
    </div>
  )
}

type Phase =
  | { kind: 'idle' }
  | { kind: 'running'; progress: { day: number; total: number; date: string; equity: number } | null }
  | { kind: 'done'; payload: BacktestResultPayload }
  | { kind: 'failed'; message: string }

/** 发起卡 + SSE 运行 + 结果卡（三个 phase 一块状态机） */
function LaunchCard() {
  const abortRef = useRef<AbortController | null>(null)
  const generationRef = useRef(0)
  const [strategyId, setStrategyId] = useState('')
  const [start, setStart] = useState('')
  const [end, setEnd] = useState('')
  const [priceBasis, setPriceBasis] = useState<PriceBasis>('qfq')
  const [positionSizing, setPositionSizing] = useState<PositionSizing>('equal')
  const [positionPolicy, setPositionPolicy] = useState<PolicyId>('vol_target')
  const [policyInputs, setPolicyInputs] = useState(DEFAULT_POLICY_INPUTS)
  const [phase, setPhase] = useState<Phase>({ kind: 'idle' })

  const strategiesQ = useQuery({
    queryKey: backtestQK.strategies,
    queryFn: backtestApi.strategies,
    staleTime: 300_000,
  })
  const runsQ = useQuery({
    queryKey: backtestQK.runs(20),
    queryFn: () => backtestApi.runs(20),
    staleTime: 30_000,
  })

  // 卸载只取消本地读取；服务端任务继续运行并留史。
  useEffect(() => () => {
    generationRef.current++
    abortRef.current?.abort()
    abortRef.current = null
  }, [])

  const launch = () => {
    if (!strategyId) return
    abortRef.current?.abort()
    const generation = ++generationRef.current
    const options: LaunchOptions = { priceBasis, positionSizing, positionPolicy, policyInputs }
    const path = strategyStreamUrl(strategyId, start || undefined, end || undefined, options)
    setPhase({ kind: 'running', progress: null })

    void (async () => {
      let retries = 0
      let lastEventId = 0
      while (generationRef.current === generation) {
        const controller = new AbortController()
        abortRef.current = controller
        let opened = false
        let terminal = false
        try {
          const headers = lastEventId > 0 ? { 'Last-Event-ID': String(lastEventId) } : undefined
          for await (const frame of readSseStream(path, {
            signal: controller.signal,
            ...(headers ? { headers } : {}),
          }, {
            onOpen: () => { opened = true },
          })) {
            if (generationRef.current !== generation || controller.signal.aborted) return
            const terminalEvent = frame.event === 'done' || frame.event === 'error'
            const id = frame.id && /^[1-9][0-9]*$/.test(frame.id) ? Number(frame.id) : NaN
            if (Number.isSafeInteger(id) && id > 0) {
              if (id <= lastEventId && !terminalEvent) continue
              if (id > lastEventId) lastEventId = id
            }
            if (frame.event === 'progress') {
              try {
                setPhase({ kind: 'running', progress: JSON.parse(frame.data) })
              } catch { /* 坏帧忽略，等待下一次 progress */ }
              continue
            }
            if (frame.event === 'done') {
              terminal = true
              try {
                setPhase({ kind: 'done', payload: JSON.parse(frame.data) })
                void runsQ.refetch()
              } catch {
                setPhase({ kind: 'failed', message: '结果载荷解析失败' })
              }
              controller.abort()
              break
            }
            if (frame.event === 'error') {
              terminal = true
              let message = '回测失败'
              try { message = JSON.parse(frame.data).message ?? message } catch { /* fallback */ }
              setPhase({ kind: 'failed', message })
              controller.abort()
              break
            }
          }
          if (controller.signal.aborted || generationRef.current !== generation) return
          if (!terminal) throw new Error(opened ? 'SSE stream ended' : 'SSE connection ended')
        } catch (error) {
          if (controller.signal.aborted || generationRef.current !== generation) return
          if (terminal) return
          if (error instanceof ApiError && error.status != null) {
            setPhase({ kind: 'failed', message: errText(error) })
            break
          }
          retries++
          if (retries > 5) {
            setPhase({ kind: 'failed', message: opened
              ? '连接断开（任务可能仍在服务端运行，稍后看历史列表）'
              : '连接失败（任务可能仍在服务端运行，稍后看历史列表）' })
            break
          }
          await new Promise<void>(resolve => {
            const done = () => {
              clearTimeout(timer)
              controller.signal.removeEventListener('abort', done)
              resolve()
            }
            const timer = setTimeout(done, Math.min(250 * retries, 1000))
            controller.signal.addEventListener('abort', done, { once: true })
          })
          continue
        } finally {
          controller.abort()
          if (abortRef.current === controller) abortRef.current = null
        }
        if (terminal) break
      }
    })()
  }

  return (
    <>
      {/* ── 发起卡 ── */}
      <div className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
        <p className="mb-2 text-[11px] font-medium text-slate-300">发起回测</p>
        <label className="mb-1 block text-[10px] text-slate-500">策略</label>
        <select
          value={strategyId}
          onChange={e => setStrategyId(e.target.value)}
          className="mb-2 w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200"
        >
          <option value="">选择策略…</option>
          {(strategiesQ.data?.strategies ?? []).map(s => (
            <option key={s.id} value={s.id}>
              {s.name}（{s.id}）
            </option>
          ))}
        </select>
        <div className="mb-2 grid grid-cols-2 gap-2">
          <div>
            <label className="mb-1 block text-[10px] text-slate-500">开始日（可空）</label>
            <input
              type="date"
              value={start}
              onChange={e => setStart(e.target.value)}
              className="w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200"
            />
          </div>
          <div>
            <label className="mb-1 block text-[10px] text-slate-500">结束日（可空）</label>
            <input
              type="date"
              value={end}
              onChange={e => setEnd(e.target.value)}
              className="w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200"
            />
          </div>
        </div>
        <label className="mb-1 block text-[10px] text-slate-500">价格口径</label>
        <div className="mb-2 flex gap-1.5">
          {([['qfq', '前复权', '缺省'], ['hfq', '后复权', '含分红送转']] as const).map(
            ([value, label, hint]) => (
              <button
                key={value}
                type="button"
                onClick={() => setPriceBasis(value)}
                className={`flex-1 rounded-lg border px-2 py-1.5 text-[11px] ${
                  priceBasis === value
                    ? 'border-sky-500/50 bg-sky-500/15 text-sky-300'
                    : 'border-slate-700 bg-slate-800/60 text-slate-400'
                }`}
              >
                {label}
                <span className="ml-1 text-[9px] text-slate-600">{hint}</span>
              </button>
            ),
          )}
        </div>
        <label className="mb-1 block text-[10px] text-slate-500">仓位分配</label>
        <select
          value={positionSizing}
          onChange={e => setPositionSizing(e.target.value as PositionSizing)}
          className="mb-2 w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200"
        >
          <option value="equal">等权（缺省）</option>
          <option value="score_weight">按评分加权</option>
          <option value="policy">策略化仓位</option>
        </select>
        {positionSizing === 'policy' && (
          <div className="mb-2 rounded-lg border border-slate-800 bg-slate-900/40 p-2">
            <select
              value={positionPolicy}
              onChange={e => setPositionPolicy(e.target.value as PolicyId)}
              className="mb-1.5 w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200"
            >
              <option value="vol_target">波动率目标（波动大少买）</option>
              <option value="drawdown">回撤自适应（反鞅缩预算）</option>
            </select>
            {positionPolicy === 'vol_target' ? (
              <div>
                <label className="mb-1 block text-[10px] text-slate-500">
                  波动率窗口（日，5–60，缺省 20）
                </label>
                <input
                  type="number"
                  inputMode="numeric"
                  value={policyInputs.window}
                  onChange={e => setPolicyInputs({ ...policyInputs, window: e.target.value })}
                  className="w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200"
                />
              </div>
            ) : (
              <div className="grid grid-cols-2 gap-2">
                <div>
                  <label className="mb-1 block text-[10px] text-slate-500">
                    容忍回撤 %（缺省 20）
                  </label>
                  <input
                    type="number"
                    inputMode="decimal"
                    value={policyInputs.maxDrawdown}
                    onChange={e => setPolicyInputs({ ...policyInputs, maxDrawdown: e.target.value })}
                    className="w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200"
                  />
                </div>
                <div>
                  <label className="mb-1 block text-[10px] text-slate-500">
                    最低预算比例（0–1，缺省 0.3）
                  </label>
                  <input
                    type="number"
                    inputMode="decimal"
                    step="0.05"
                    value={policyInputs.floorScale}
                    onChange={e => setPolicyInputs({ ...policyInputs, floorScale: e.target.value })}
                    className="w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200"
                  />
                </div>
              </div>
            )}
            <p className="mt-1 text-[9px] text-slate-600">
              每个买入日按当日候选/近期收益/组合状态计算权重与预算缩放；算不动时当日回退等权。
            </p>
          </div>
        )}
        <p className="mb-2 text-[9px] leading-relaxed text-slate-600">
          区间缺省 = 最近 180 日；同参数重复发起会命中既有任务（不重复执行）。
        </p>
        <button
          type="button"
          disabled={!strategyId || phase.kind === 'running'}
          onClick={launch}
          className="flex w-full items-center justify-center gap-1.5 rounded-lg bg-sky-600/80 py-2 text-[12px] font-medium text-white active:bg-sky-700 disabled:opacity-40"
        >
          <Play className="h-3.5 w-3.5" />
          {phase.kind === 'running' ? '回测运行中…' : '运行回测'}
        </button>
      </div>

      {/* ── 运行/结果/错误 ── */}
      {phase.kind === 'running' && (
        <div className="mb-3 rounded-xl border border-sky-500/30 bg-sky-500/5 p-3">
          <div className="flex items-center gap-2">
            <SpinLoading color="primary" style={{ '--size': '16px' } as React.CSSProperties} />
            <span className="text-[12px] text-sky-300">回测进行中（服务端执行，关闭页面不中断）</span>
          </div>
          {phase.progress && (
            <div className="mt-2">
              <div className="h-1.5 w-full overflow-hidden rounded-full bg-slate-800">
                <div
                  className="h-full rounded-full bg-sky-500"
                  style={{
                    width: `${phase.progress.total > 0
                      ? Math.round((phase.progress.day / phase.progress.total) * 100)
                      : 0}%`,
                  }}
                />
              </div>
              <p className="mt-1 font-mono text-[10px] text-slate-500">
                {phase.progress.date} · {phase.progress.day}/{phase.progress.total} 日 ·
                净值 {fmtNum(phase.progress.equity, 0)}
              </p>
            </div>
          )}
        </div>
      )}
      {phase.kind === 'failed' && (
        <p className="mb-3 rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {phase.message}
        </p>
      )}
      {phase.kind === 'done' && (
        <div className="mb-3 rounded-xl border border-emerald-500/30 bg-emerald-500/5 p-3">
          <p className="mb-2 text-[11px] font-medium text-emerald-300">
            回测完成 · {((phase.payload.elapsed_ms ?? 0) / 1000).toFixed(1)}s
          </p>
          <div className="grid grid-cols-4 gap-1.5">
            <Cell label="总收益" value={fmtPct(stat(phase.payload.stats, 'total_return'))} />
            <Cell label="年化" value={fmtPct(stat(phase.payload.stats, 'annual_return'))} />
            <Cell label="最大回撤" value={fmtPct(stat(phase.payload.stats, 'max_drawdown'))} />
            <Cell label="夏普" value={fmtNum(stat(phase.payload.stats, 'sharpe'))} />
            <Cell label="胜率" value={fmtPct(stat(phase.payload.stats, 'win_rate'))} />
            <Cell label="盈亏比" value={fmtNum(stat(phase.payload.stats, 'profit_factor'))} />
            <Cell label="笔数" value={String(stat(phase.payload.stats, 'n_trades') ?? '—')} />
            <Cell label="交易天数" value={String(stat(phase.payload.stats, 'n_days') ?? '—')} />
          </div>
          <BenchmarkBlock stats={phase.payload.stats} />
          <DiagnosticsBlock stats={phase.payload.stats} />
          <p className="mt-2 text-[9px] text-slate-600">
            完整曲线/逐笔明细见桌面端；本次运行已入历史留痕（列表下方）。
          </p>
        </div>
      )}
    </>
  )
}

/** 历史详情（指标网格 + request 摘要 + 世代诚实提示 + 免责） */
function RunDetail({ runKey, onBack }: { runKey: string; onBack: () => void }) {
  const q = useQuery({
    queryKey: backtestQK.run(runKey),
    queryFn: () => backtestApi.run(runKey),
    staleTime: 60_000,
  })
  if (q.isPending) {
    return (
      <div className="grid place-items-center py-24">
        <SpinLoading color="primary" />
      </div>
    )
  }
  if (q.isError) {
    return (
      <div className="p-3 pb-20">
        <button type="button" onClick={onBack} className="mb-2 flex items-center gap-1 text-[12px] text-slate-400">
          <ArrowLeft className="h-3.5 w-3.5" /> 返回列表
        </button>
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {errText(q.error)}
        </p>
      </div>
    )
  }
  const d = q.data
  const stCls = STATUS_CLS[d.status] ?? 'bg-slate-500/15 text-slate-400'
  return (
    <div className="p-3 pb-20">
      <button
        type="button"
        onClick={onBack}
        className="mb-2 flex items-center gap-1 text-[12px] text-slate-400"
      >
        <ArrowLeft className="h-3.5 w-3.5" /> 全部运行
      </button>
      <div className="mb-2 flex items-center gap-2">
        <h1 className="truncate font-mono text-[13px] text-slate-200">{d.run_key}</h1>
        <span className={`shrink-0 rounded px-1.5 py-0.5 text-[10px] ${stCls}`}>
          {statusLabel(d.status)}
        </span>
        <span className="ml-auto shrink-0 text-[10px] text-slate-600">{fmtTime(d.created_at)}</span>
      </div>
      <p className="mb-2 text-[10px] text-slate-500">
        {d.strategy_id} · {d.start_date ?? '?'} ~ {d.end_date ?? '?'}
        {d.duration_ms != null ? ` · ${(d.duration_ms / 1000).toFixed(1)}s` : ''}
      </p>

      {d.data_stale && (
        <p className="mb-2 rounded-xl border border-amber-500/30 bg-amber-500/10 p-2.5 text-[11px] text-amber-400">
          日K数据在本次运行后已被修正——以下指标为当时数据口径（历史留痕不追溯改写）。
        </p>
      )}
      {d.error_summary && (
        <p className="mb-2 rounded-xl border border-rose-500/30 bg-rose-500/10 p-2.5 text-[11px] text-rose-400">
          {d.error_summary}
        </p>
      )}
      {d.status !== 'SUCCEEDED' && !d.error_summary && (
        <p className="mb-2 rounded-xl border border-slate-800 bg-slate-900/60 p-2.5 text-[11px] text-slate-500">
          状态 {statusLabel(d.status)} · 非成功运行不渲染指标
        </p>
      )}
      {d.status === 'SUCCEEDED' && (
        <>
          <div className="mb-3 grid grid-cols-4 gap-1.5">
            <Cell label="总收益" value={fmtPct(stat(d.metrics, 'total_return'))} />
            <Cell label="年化" value={fmtPct(stat(d.metrics, 'annual_return'))} />
            <Cell label="最大回撤" value={fmtPct(stat(d.metrics, 'max_drawdown'))} />
            <Cell label="夏普" value={fmtNum(stat(d.metrics, 'sharpe'))} />
            <Cell label="胜率" value={fmtPct(stat(d.metrics, 'win_rate'))} />
            <Cell label="盈亏比" value={fmtNum(stat(d.metrics, 'profit_factor'))} />
            <Cell label="笔数" value={String(stat(d.metrics, 'n_trades') ?? '—')} />
            <Cell label="期末净值" value={fmtNum(stat(d.metrics, 'final_equity'), 0)} />
          </div>
          {d.metrics && (
            <>
              <BenchmarkBlock stats={d.metrics} />
              <DiagnosticsBlock stats={d.metrics} />
            </>
          )}
        </>
      )}
      <p className="mb-2 text-[9px] leading-relaxed text-slate-600">
        参数摘要：matching {String(d.request.matching ?? '—')} · 初始资金{' '}
        {String(d.request.initial_capital ?? '—')} · 手续费率{' '}
        {String(d.request.fees_pct ?? '—')} · 滑点{' '}
        {String(d.request.slippage_bps ?? '—')} bps
        {d.request.price_basis != null && d.request.price_basis !== 'qfq' && (
          <> · 价格口径 {String(d.request.price_basis)}</>
        )}
        {d.request.position_policy != null && (
          <> · 策略化仓位 {String(d.request.position_policy)}</>
        )}
      </p>
      <p className="text-[9px] leading-relaxed text-slate-600">{d.disclaimer}</p>
    </div>
  )
}

/** 历史列表行 */
function RunRow({ run, onOpen }: { run: BacktestRunRow; onOpen: () => void }) {
  const stCls = STATUS_CLS[run.status] ?? 'bg-slate-500/15 text-slate-400'
  return (
    <button
      type="button"
      onClick={onOpen}
      className="w-full rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-left active:bg-slate-800/60"
    >
      <div className="flex items-center gap-2">
        <span className="truncate text-[12px] text-slate-200">{run.strategy_id}</span>
        <span className={`shrink-0 rounded px-1.5 py-0.5 text-[9px] ${stCls}`}>
          {statusLabel(run.status)}
        </span>
        {run.data_stale && (
          <span className="shrink-0 rounded bg-amber-500/15 px-1.5 py-0.5 text-[9px] text-amber-400">
            数据已修正
          </span>
        )}
        <span className="ml-auto shrink-0 text-[9px] text-slate-600">{fmtTime(run.created_at)}</span>
      </div>
      <p className="mt-1 text-[10px] text-slate-500">
        {run.start_date ?? '?'} ~ {run.end_date ?? '?'}
      </p>
      {run.status === 'SUCCEEDED' && (
        <p className="mt-0.5 font-mono text-[10px] text-slate-600">
          收益 {fmtPct(run.total_return)} · 回撤 {fmtPct(run.max_drawdown)} · 夏普{' '}
          {fmtNum(run.sharpe)} · {run.n_trades ?? '—'} 笔
        </p>
      )}
      {run.status !== 'SUCCEEDED' && (
        <p className="mt-0.5 text-[10px] text-slate-600">非成功运行——无指标（如实）</p>
      )}
    </button>
  )
}

export default function BacktestPage() {
  const [openRunKey, setOpenRunKey] = useState<string | null>(null)

  const runsQ = useQuery({
    queryKey: backtestQK.runs(20),
    queryFn: () => backtestApi.runs(20),
    staleTime: 30_000,
  })

  if (openRunKey) {
    return <RunDetail runKey={openRunKey} onBack={() => setOpenRunKey(null)} />
  }

  return (
    <div className="p-3 pb-20">
      <h1 className="mb-1 flex items-center gap-1.5 text-[15px] font-medium text-slate-200">
        <History className="h-4 w-4" /> 策略回测
      </h1>
      <p className="mb-3 text-[10px] leading-relaxed text-slate-600">
        历史模拟验证：判断放回历史里检验，运行留痕不随重启丢失。结果为历史模拟
        事实，不构成投资建议。
      </p>

      <LaunchCard />

      <p className="mb-2 mt-1 text-[11px] font-medium text-slate-400">历史运行</p>
      {runsQ.isPending && (
        <div className="grid place-items-center py-8">
          <SpinLoading color="primary" />
        </div>
      )}
      {runsQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {errText(runsQ.error)}
        </p>
      )}
      {runsQ.isSuccess && (runsQ.data.runs ?? []).length === 0 && (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          暂无运行留痕 · 发起一次回测后这里如实记录（成功/失败/取消都入史）
        </div>
      )}
      <div className="space-y-2">
        {(runsQ.data?.runs ?? []).map(r => (
          <RunRow key={r.run_key} run={r} onOpen={() => setOpenRunKey(r.run_key)} />
        ))}
      </div>
      <p className="mt-3 text-[9px] leading-relaxed text-slate-600">
        历史模拟回测，不构成投资建议。
      </p>
    </div>
  )
}
