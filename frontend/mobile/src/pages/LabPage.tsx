import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { SpinLoading } from 'antd-mobile'
import { ArrowLeft, FlaskConical } from 'lucide-react'
import { miningApi } from '../api/mining'
import type { MiningCandidate, MiningRunRow } from '../api/mining'
import { guardianApi } from '../api/guardian'
import type { GuardianRunRow } from '../api/guardian'
import { strategyPoolApi } from '../api/strategyPool'
import { poolSummary } from '../lib/strategyPool'
import { GUARDIAN_STATUSES, statusClass, summarizeProfiles } from '../lib/guardianSummary'
import { ApiError } from '../api/client'

// 实验室战报页（M12-P4 票）：mining sidecar 批量回测的只读移动面——run 列表
// （状态/区间/预算档/候选数）→ 战报详情（summary 指标格 + 候选卡 OOS 指标）。
// 发起新 run 不在此票（桌面面已有）。红线（VT 方法论纪律）：战报是历史数据
// 挖掘结果，OOS 指标是样本外验证不是未来收益保证；confidence=low 的候选
// 原样呈现不美化；不构成荐股、不做一键晋级（晋级面在桌面）。

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

function fmtTime(ms: number | null): string {
  if (!ms) return '—'
  const d = new Date(ms)
  return `${d.getMonth() + 1}/${d.getDate()} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

function fmtPct(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${v >= 0 ? '+' : ''}${(v * 100).toFixed(1)}%`
}

function fmtNum(v: number | null | undefined, digits = 2): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v.toFixed(digits)
}

const STATUS_CLS: Record<string, string> = {
  succeeded: 'bg-emerald-500/15 text-emerald-400',
  succeeded_budget_exhausted: 'bg-amber-500/15 text-amber-400',
  failed: 'bg-rose-500/15 text-rose-400',
  cancelled: 'bg-slate-500/15 text-slate-400',
  interrupted: 'bg-slate-500/15 text-slate-400',
  running: 'bg-sky-500/15 text-sky-400',
  queued: 'bg-slate-500/15 text-slate-400',
  cancelling: 'bg-amber-500/15 text-amber-400',
}

function statusLabel(s: string): string {
  const map: Record<string, string> = {
    succeeded: '完成',
    succeeded_budget_exhausted: '完成·预算尽',
    failed: '失败',
    cancelled: '已取消',
    interrupted: '被打断',
    running: '运行中',
    queued: '排队',
    cancelling: '取消中',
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

/** 候选卡：name/kind + OOS 四指标 + 折数与置信度（low 原样呈现不美化） */
function CandidateCard({ c }: { c: MiningCandidate }) {
  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="mb-1.5 flex items-center gap-1.5">
        <span className="truncate text-[12px] font-medium text-slate-200">{c.name}</span>
        <span className="shrink-0 rounded bg-slate-800 px-1.5 py-0.5 text-[9px] text-slate-500">
          {c.kind === 'factor_combination' ? '因子组合' : c.kind}
        </span>
        <span
          className={`ml-auto shrink-0 rounded px-1.5 py-0.5 text-[9px] ${
            c.confidence === 'high'
              ? 'bg-emerald-500/15 text-emerald-400'
              : c.confidence === 'medium'
                ? 'bg-sky-500/15 text-sky-400'
                : 'bg-slate-800 text-slate-500'
          }`}
        >
          置信 {c.confidence}
        </span>
      </div>
      <div className="grid grid-cols-4 gap-1.5">
        <Cell label="OOS 收益" value={fmtPct(c.oos_return)} tone={c.oos_return >= 0 ? 'text-red-400' : 'text-emerald-400'} />
        <Cell label="OOS 夏普" value={fmtNum(c.oos_sharpe)} />
        <Cell label="OOS 回撤" value={fmtPct(c.oos_max_drawdown)} />
        <Cell label="OOS 笔数" value={String(c.oos_n_trades ?? '—')} />
      </div>
      <p className="mt-1.5 text-[10px] text-slate-600">
        有效折 {c.valid_folds}/{c.valid_folds + c.skipped_folds} · 正收益折占比{' '}
        {fmtPct(c.oos_positive_fold_ratio)} · 最差折夏普 {fmtNum(c.oos_worst_sharpe)}
        {c.strategy_id ? ` · 已晋级 ${c.strategy_id}` : ''}
      </p>
    </div>
  )
}

/** run 详情（succeeded 才拉 result——其他状态如实显示 error/进度） */
function RunDetail({ run, onBack }: { run: MiningRunRow; onBack: () => void }) {
  const resultQ = useQuery({
    queryKey: ['mining-result', run.run_id],
    queryFn: () => miningApi.result(run.run_id),
    enabled: run.status === 'succeeded',
    staleTime: 600_000,
  })
  const stCls = STATUS_CLS[run.status] ?? 'bg-slate-500/15 text-slate-400'
  return (
    <div className="p-3 pb-20">
      <button
        type="button"
        onClick={onBack}
        className="mb-2 flex items-center gap-1 text-[12px] text-slate-400"
      >
        <ArrowLeft className="h-3.5 w-3.5" /> 全部战报
      </button>
      <div className="mb-2 flex items-center gap-2">
        <h1 className="font-mono text-[13px] text-slate-200">{run.run_id.slice(0, 8)}</h1>
        <span className={`rounded px-1.5 py-0.5 text-[10px] ${stCls}`}>{statusLabel(run.status)}</span>
        <span className="ml-auto text-[10px] text-slate-600">{fmtTime(run.created_at)}</span>
      </div>
      <p className="mb-2 text-[10px] text-slate-600">
        {run.request.start} ~ {run.request.end} · {run.request.budget_profile} ·{' '}
        {(run.request.strategy_ids ?? []).join(' / ')}
      </p>

      {run.error && (
        <p className="mb-2 rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {run.error}
        </p>
      )}

      {run.status !== 'succeeded' && !run.error && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-xs text-slate-500">
          状态 {statusLabel(run.status)} · 非终态战报不渲染指标（桌面面可看实时进度）
        </p>
      )}

      {resultQ.isPending && run.status === 'succeeded' && (
        <div className="grid place-items-center py-10"><SpinLoading color="primary" /></div>
      )}
      {resultQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {errText(resultQ.error)}
        </p>
      )}
      {resultQ.data && (
        <>
          <div className="mb-3 grid grid-cols-4 gap-1.5">
            <Cell label="候选数" value={String(resultQ.data.summary.candidate_count ?? '—')} />
            <Cell label="有效折" value={String(resultQ.data.summary.valid_fold_count ?? '—')} />
            <Cell label="置信度" value={resultQ.data.summary.confidence ?? '—'} />
            <Cell label="耗时" value={`${((resultQ.data.summary.elapsed_ms ?? 0) / 1000).toFixed(1)}s`} />
          </div>
          <div className="space-y-2">
            {(resultQ.data.candidates ?? []).map(c => (
              <CandidateCard key={c.signature} c={c} />
            ))}
          </div>
          <p className="mt-2 text-[9px] leading-relaxed text-slate-600">
            战报为历史数据挖掘结果（OOS=样本外验证），不代表未来收益；置信度 low
            的候选原样呈现——样本量不足以支持结论。不构成荐股。
          </p>
        </>
      )}
    </div>
  )
}

export default function LabPage() {
  const [tab, setTab] = useState<'mining' | 'guardian'>('mining')
  const [openRun, setOpenRun] = useState<MiningRunRow | null>(null)

  const runsQ = useQuery({ queryKey: ['mining-runs'], queryFn: miningApi.runs, staleTime: 60_000 })
  // M113：策略池只读镜像（候选「已晋级」的去向；写面在桌面，M107 纪律）
  const poolQ = useQuery({ queryKey: ['strategy-pool'], queryFn: strategyPoolApi.snapshot, staleTime: 60_000 })
  const pool = poolSummary(poolQ.data)

  if (openRun) {
    return <RunDetail run={openRun} onBack={() => setOpenRun(null)} />
  }

  return (
    <div className="p-3 pb-20">
      <h1 className="mb-1 flex items-center gap-1.5 text-[15px] font-medium text-slate-200">
        <FlaskConical className="h-4 w-4" /> 实验室战报
      </h1>
      {/* M86：守护战报 tab（M11-P4 只读移动面）——挖掘/守护双 tab */}
      <div className="mb-3 flex gap-1.5">
        {([['mining', '挖掘战报'], ['guardian', '守护战报']] as const).map(([k, label]) => (
          <button
            key={k}
            type="button"
            onClick={() => setTab(k)}
            className={`rounded-md px-2.5 py-1 text-[11px] transition-colors ${
              tab === k ? 'bg-sky-500/20 text-sky-300' : 'bg-slate-800/60 text-slate-400'
            }`}
          >
            {label}
          </button>
        ))}
      </div>
      {tab === 'guardian' && <GuardianRuns />}
      {tab !== 'guardian' && (
      <>
      <p className="mb-3 text-[10px] leading-relaxed text-slate-600">
        策略 × 因子批量回测的挖掘战报（sidecar 只读镜像）。OOS 指标为样本外
        历史验证，不代表未来收益；不构成荐股。
      </p>

      {/* [M113] 策略池只读镜像（候选「已晋级」的去向；入池/归档写面在桌面） */}
      {poolQ.isSuccess && (
        <div className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
          <div className="flex items-baseline gap-2">
            <span className="text-[11px] text-slate-300">策略池 {pool.inPool} 个</span>
            {pool.archived > 0 && (
              <span className="rounded bg-slate-800 px-1.5 py-0.5 text-[9px] text-slate-500">
                库存归档 {pool.archived}
              </span>
            )}
            <span className="ml-auto text-[9px] text-slate-600">rev {poolQ.data.revision}</span>
          </div>
          {pool.rows.length > 0 && (
            <div className="mt-2 space-y-1">
              {pool.rows.slice(0, 8).map(r => (
                <div key={r.id} className="flex items-center gap-1.5 text-[10px]">
                  <span className="truncate font-mono text-slate-300">{r.id}</span>
                  {r.group && (
                    <span className="shrink-0 rounded bg-slate-800 px-1 py-px text-[9px] text-slate-500">
                      {r.group}
                    </span>
                  )}
                </div>
              ))}
              {pool.rows.length > 8 && (
                <p className="text-[9px] text-slate-600">其余 {pool.rows.length - 8} 个见桌面端策略池</p>
              )}
            </div>
          )}
          {pool.rows.length === 0 && (
            <p className="mt-1 text-[10px] text-slate-500">池为空 · 桌面端入池/晋级后此处可见</p>
          )}
        </div>
      )}

      {runsQ.isPending && (
        <div className="grid place-items-center py-10"><SpinLoading color="primary" /></div>
      )}
      {runsQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {errText(runsQ.error)}
        </p>
      )}
      {runsQ.isSuccess && (runsQ.data.items ?? []).length === 0 && (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          暂无挖掘战报 · 在桌面端发起策略挖掘后此处只读镜像
        </div>
      )}
      <div className="space-y-2">
        {(runsQ.data?.items ?? []).map(r => {
          const stCls = STATUS_CLS[r.status] ?? 'bg-slate-500/15 text-slate-400'
          return (
            <button
              key={r.run_id}
              type="button"
              onClick={() => setOpenRun(r)}
              className="w-full rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-left active:bg-slate-800/60"
            >
              <div className="flex items-center gap-2">
                <span className="font-mono text-[12px] text-slate-200">{r.run_id.slice(0, 8)}</span>
                <span className={`rounded px-1.5 py-0.5 text-[9px] ${stCls}`}>{statusLabel(r.status)}</span>
                <span className="ml-auto text-[9px] text-slate-600">{fmtTime(r.created_at)}</span>
              </div>
              <p className="mt-1 text-[10px] text-slate-500">
                {r.request.start} ~ {r.request.end} · {r.request.budget_profile}
                {r.summary?.candidate_count != null ? ` · ${r.summary.candidate_count} 候选` : ''}
              </p>
              {(r.request.strategy_ids ?? []).length > 0 && (
                <p className="mt-0.5 truncate text-[9px] text-slate-600">
                  {(r.request.strategy_ids ?? []).join(' / ')}
                </p>
              )}
            </button>
          )
        })}
      </div>
      </>
      )}
    </div>
  )
}

// ── M86 守护战报（只读；策略守护 run 列表 + 详情展开）─────────────────

const GUARDIAN_STATUS_CLS: Record<string, string> = {
  succeeded: 'bg-emerald-500/15 text-emerald-400',
  failed: 'bg-rose-500/15 text-rose-400',
  cancelled: 'bg-slate-500/15 text-slate-400',
}

function GuardianRuns() {
  const [openId, setOpenId] = useState<string | null>(null)
  const runsQ = useQuery({ queryKey: ['guardian-runs'], queryFn: () => guardianApi.runs(20), staleTime: 60_000 })
  // M107：档案池只读镜像（状态分布 + 告警数 + 进行中 run）。写面（adopt/drop/
  // rerun）在桌面且仅 ADMIN——移动端不做写入口，避免 403 文案 toast 干扰。
  const overviewQ = useQuery({
    queryKey: ['guardian-overview'],
    queryFn: () => guardianApi.overview(),
    staleTime: 60_000,
  })
  const summary = summarizeProfiles(overviewQ.data?.items)

  return (
    <>
      <p className="mb-3 text-[10px] leading-relaxed text-slate-600">
        策略守护复验战报（守护引擎只读镜像——桌面 adopt/drop/发起面之外的历史
        快照）。守护报告是历史复验统计，不构成荐股。
      </p>
      {overviewQ.isSuccess && (
        <div className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
          <div className="flex items-baseline gap-2">
            <span className="text-[11px] text-slate-300">守护中 {summary.total} 个</span>
            {summary.alerts > 0 && (
              <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-[9px] text-amber-400">
                {summary.alerts} 个连续观察告警
              </span>
            )}
            {overviewQ.data?.active_run && (
              <span className="ml-auto rounded bg-sky-500/15 px-1.5 py-0.5 text-[9px] text-sky-300">
                复验进行中
              </span>
            )}
          </div>
          {summary.total > 0 && (
            <div className="mt-2 flex flex-wrap gap-1.5">
              {GUARDIAN_STATUSES.map((status) =>
                summary[status] > 0 ? (
                  <span key={status}
                    className={`rounded px-1.5 py-0.5 text-[9px] ${statusClass(status)}`}>
                    {status} {summary[status]}
                  </span>
                ) : null)}
              {summary.unknown > 0 && (
                <span className={`rounded px-1.5 py-0.5 text-[9px] ${statusClass(undefined)}`}>
                  未知态 {summary.unknown}
                </span>
              )}
            </div>
          )}
          {summary.total === 0 && (
            <p className="mt-1 text-[10px] text-slate-500">档案池为空 · 桌面端 adopt 后此处可见</p>
          )}
          {overviewQ.data?.config?.guardian_schedule_enabled !== undefined && (
            <p className="mt-2 text-[9px] text-slate-600">
              每日自动复验：{overviewQ.data.config.guardian_schedule_enabled ? '已启用' : '未启用'}
              {overviewQ.data.config.guardian_watch_pct != null
                ? ` · 观察阈值 ${(overviewQ.data.config.guardian_watch_pct * 100).toFixed(0)}%`
                : ''}
            </p>
          )}
        </div>
      )}
      {runsQ.isPending && (
        <div className="grid place-items-center py-10"><SpinLoading color="primary" /></div>
      )}
      {runsQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {errText(runsQ.error)}
        </p>
      )}
      {runsQ.isSuccess && (runsQ.data.items ?? []).length === 0 && (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          暂无守护战报 · 在桌面端 adopt/复验后此处只读镜像
        </div>
      )}
      <div className="space-y-2">
        {(runsQ.data?.items ?? []).map(r => (
          <GuardianRunCard key={r.run_id} row={r} open={openId === r.run_id}
            onToggle={() => setOpenId(openId === r.run_id ? null : r.run_id)} />
        ))}
      </div>
    </>
  )
}

function GuardianRunCard({ row, open, onToggle }: {
  row: GuardianRunRow
  open: boolean
  onToggle: () => void
}) {
  const detailQ = useQuery({
    queryKey: ['guardian-run', row.run_id],
    queryFn: () => guardianApi.run(row.run_id),
    enabled: open && row.status === 'succeeded',
    staleTime: 5 * 60_000,
  })
  const stCls = GUARDIAN_STATUS_CLS[row.status] ?? 'bg-sky-500/15 text-sky-400'
  const ids = Array.isArray(row.request?.strategy_ids) ? (row.request?.strategy_ids as string[]) : []
  // 主位放运行语义（run_id 是无信息的随机定位符——首行只给 8 位灰码读不出任何
  // 东西）。mode 由后端 validate 必写（recheck=档案复验 / combinations=组合扫描）；
  // strategy_ids 缺省/null = 全池扫描（列表接口不带 detail，此处按 request 判断）。
  const mode = typeof row.request?.mode === 'string' ? row.request.mode : 'recheck'
  const modeLabel = mode === 'combinations' ? '组合扫描' : '档案复验'
  const scope = ids.length > 0 ? `${ids.length} 策略` : '全池'
  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60">
      <button type="button" onClick={onToggle}
        className="w-full p-3 text-left active:bg-slate-800/60">
        <div className="flex items-center gap-2">
          <span className="text-[12px] font-medium text-slate-200">{modeLabel}</span>
          <span className={`rounded px-1.5 py-0.5 text-[9px] ${stCls}`}>{row.status}</span>
          <span className="ml-auto text-[9px] text-slate-600">{fmtTime(Date.parse(row.created_at ?? ''))}</span>
        </div>
        <p className="mt-1 flex items-center gap-1.5 text-[9px] text-slate-600">
          <span className="font-mono">{row.run_id.slice(0, 8)}</span>
          <span>·</span>
          <span>{scope}</span>
          {ids.length > 0 && <span className="truncate">· {ids.join(' / ')}</span>}
        </p>
        {row.error && <p className="mt-1 text-[9px] text-rose-400/80">{String(row.error).slice(0, 80)}</p>}
      </button>
      {open && (
        <div className="border-t border-slate-800/60 px-3 py-2">
          {detailQ.isPending && <p className="py-2 text-[10px] text-slate-500">加载守护报告…</p>}
          {detailQ.isError && (
            <p className="text-[10px] text-rose-400/80">{errText(detailQ.error)}</p>
          )}
          {detailQ.data?.summary != null && (
            <pre className="max-h-72 overflow-auto whitespace-pre-wrap break-all font-mono text-[10px] leading-relaxed text-slate-300">
              {JSON.stringify(detailQ.data.summary, null, 2)}
            </pre>
          )}
          {detailQ.data?.summary == null && !detailQ.isPending && !detailQ.isError && (
            <p className="text-[10px] text-slate-500">该 run 无守护报告（未完成或历史行）</p>
          )}
        </div>
      )}
    </div>
  )
}
