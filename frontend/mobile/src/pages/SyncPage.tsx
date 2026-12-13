import { useCallback, useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { PullToRefresh, Toast } from 'antd-mobile'
import { pipelineApi } from '../api/pipeline'
import type { JobsResponse, PipelineJobDetail, PipelineJobSummary } from '../api/pipeline'
import { financialSyncApi } from '../api/stockdetail'
import type { FinancialStatus } from '../api/stockdetail'

// 数据同步页（mobile-sync 票）：补齐移动端拉新数据入口缺口——此前
// POST /api/pipeline/run（盘后管道）仅桌面「数据」页/看板「获取数据」可达，
// 移动端市场页数据停在旧交易日时用户无路可走。复用桌面 PipelineTspController
// 全部语义：run 异步启动（{job_id, reused} 幂等复用）→ jobs/{id} 进度轮询
// （任务级 progress，无分阶段日志诚实呈现）→ jobs 列表（最近 20 行）。
// 轮询 3s 间隔随桌面 PipelineTspController 前端口径；终态自停。

type Tone = 'green' | 'gray' | 'red' | 'amber' | 'sky'

const TONE_CLASS: Record<Tone, string> = {
  green: 'border-emerald-500/30 bg-emerald-500/15 text-emerald-400',
  gray: 'border-slate-500/30 bg-slate-500/15 text-slate-400',
  red: 'border-rose-500/30 bg-rose-500/15 text-rose-400',
  amber: 'border-amber-500/30 bg-amber-500/15 text-amber-400',
  sky: 'border-sky-500/30 bg-sky-500/15 text-sky-400',
}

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
  const s = status.toUpperCase()
  if (s === 'SUCCEEDED') return <Badge tone="green">成功</Badge>
  if (s === 'RUNNING') return <Badge tone="sky">运行中</Badge>
  if (s === 'FAILED') return <Badge tone="red">失败</Badge>
  return <Badge tone="gray">{status.toLowerCase()}</Badge>
}

function fmtTime(iso?: string | null): string {
  if (!iso) return '—'
  const ms = Date.parse(iso)
  if (!Number.isFinite(ms)) return iso
  const d = new Date(ms)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

function errText(e: unknown): string {
  return e instanceof Error ? e.message : '加载失败'
}

const JOB_NAMES: Record<string, string> = {
  'post-market': '盘后同步',
  'pre-market': '盘前同步',
  'adj-factor-sync': '复权因子',
}

function jobTitle(name: string): string {
  return JOB_NAMES[name] ?? name
}

export default function SyncPage() {
  const [jobs, setJobs] = useState<PipelineJobSummary[] | null>(null)
  const [loadErr, setLoadErr] = useState<string | null>(null)
  const [running, setRunning] = useState(false)
  const [detail, setDetail] = useState<PipelineJobDetail | null>(null)
  const [finst, setFinst] = useState<FinancialStatus | null>(null)
  const pollRef = useRef<ReturnType<typeof setInterval> | null>(null)
  const pollEpoch = useRef(0)
  const mountedRef = useRef(false)

  const load = useCallback(async (): Promise<JobsResponse | null> => {
    let response: JobsResponse | null = null
    try {
      response = await pipelineApi.jobs()
      setJobs(response.jobs)
      setLoadErr(null)
    } catch (e) {
      setLoadErr(errText(e))
    }
    // M114：财务表状态（个股页财务摘要卡的数据底座；只读，触发面在桌面/API）
    try {
      setFinst(await financialSyncApi.status())
    } catch {
      setFinst(null) // 状态读取失败不阻塞管道面（主面在 try 内已各自兜底）
    }
    return response
  }, [])

  const stopPoll = useCallback(() => {
    pollEpoch.current++
    if (pollRef.current) {
      clearInterval(pollRef.current)
      pollRef.current = null
    }
  }, [])

  const startPoll = useCallback((jobId: string) => {
    stopPoll()
    const epoch = pollEpoch.current
    pollRef.current = setInterval(async () => {
      try {
        const d = await pipelineApi.jobDetail(jobId)
        if (!mountedRef.current || epoch !== pollEpoch.current) return
        setDetail(d)
        if (d.status === 'succeeded' || d.status === 'failed') {
          stopPoll()
          setRunning(false)
          if (d.status === 'succeeded') Toast.show({ content: '同步完成', duration: 1500 })
          else Toast.show({ content: `同步失败：${d.error ?? '未知错误'}`, duration: 2500 })
          void load()
        }
      } catch {
        // 轮询单次失败静默（下一轮再试），不打断运行态
      }
    }, 3000)
  }, [load, stopPoll])

  const resumeActiveJob = useCallback(async () => {
    const response = await load()
    if (!mountedRef.current) return
    const jobId = response?.active_id
    if (!jobId) {
      setRunning(false)
      return
    }
    setRunning(true)
    try {
      const current = await pipelineApi.jobDetail(jobId)
      if (!mountedRef.current) return
      setDetail(current)
      if (current.status === 'running') startPoll(jobId)
      else setRunning(false)
    } catch {
      if (mountedRef.current) startPoll(jobId)
    }
  }, [load, startPoll])

  useEffect(() => {
    mountedRef.current = true
    void Promise.resolve().then(() => resumeActiveJob())
    return () => {
      mountedRef.current = false
      stopPoll()
    }
  }, [resumeActiveJob, stopPoll])

  const triggerRun = async () => {
    if (running) return
    setRunning(true)
    try {
      const resp = await pipelineApi.runPostMarket()
      if (resp.reused) {
        Toast.show({ content: '当日任务已在运行/已完成（幂等复用）', duration: 2000 })
        await resumeActiveJob()
        return
      }
      Toast.show({ content: '同步已启动', duration: 1500 })
      setDetail({ id: resp.job_id, status: 'running', stage: 'post-market', progress: 50, stage_pct: 50, log: [], started_at: null, finished_at: null, duration_s: null, result: null, error: null })
      startPoll(resp.job_id)
    } catch (e) {
      setRunning(false)
      Toast.show({ content: `启动失败：${errText(e)}`, duration: 2500 })
    }
  }

  const progressPct = detail?.status === 'running' ? detail.progress : detail?.status === 'succeeded' || detail?.status === 'failed' ? 100 : null

  return (
    <PullToRefresh
      onRefresh={async () => {
        await load()
      }}
    >
      <section className="mb-4">
        <button
          onClick={() => void triggerRun()}
          disabled={running}
          className={`w-full rounded-xl border px-4 py-3 text-sm font-medium transition-colors ${
            running
              ? 'cursor-not-allowed border-slate-700 bg-slate-800/60 text-slate-500'
              : 'border-sky-500/40 bg-sky-500/15 text-sky-300 active:bg-sky-500/25'
          }`}
        >
          {running ? '同步运行中…' : '立即同步（盘后管道）'}
        </button>
        <p className="mt-1.5 px-1 text-[11px] leading-relaxed text-slate-500">
          拉取全市场日K / 复权 / enriched / 指数与市场指标（幂等：当日已完成则复用，不重复执行）。
        </p>
      </section>

      {/* [M114] 财务表状态（五表 rows/symbols 如实；个股页「财务摘要」卡吃 metrics 表——
          用户问「为什么财务摘要空着」的答案在此。syncing 是 FIN-501 单飞标志。
          rows=0 不写「未同步」字样以外的解读——0 行本身就是事实。 */}
      {finst && (
        <section className="mb-4 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
          <div className="flex items-center justify-between">
            <h2 className="text-xs font-medium tracking-wider text-slate-500">财务数据表</h2>
            {finst.syncing ? (
              <Badge tone="sky">同步中…</Badge>
            ) : finst.available ? (
              <Badge tone="green">已同步</Badge>
            ) : (
              <Badge tone="gray">尚无数据</Badge>
            )}
          </div>
          <div className="mt-2 grid grid-cols-5 gap-1 text-center">
            {[
              ['指标', 'metrics'],
              ['利润', 'income'],
              ['资产', 'balance_sheet'],
              ['现金流', 'cash_flow'],
              ['股本', 'shares'],
            ].map(([label, key]) => (
              <div key={key} className="rounded-lg bg-slate-800/30 px-1 py-1.5">
                <p className="text-[9px] text-slate-500">{label}</p>
                <p className={`font-mono text-[12px] ${finst.tables[key]?.rows ? 'text-slate-200' : 'text-slate-600'}`}>
                  {finst.tables[key]?.rows ?? 0}
                </p>
                <p className="text-[9px] text-slate-600">{finst.tables[key]?.symbols ?? 0} 标的</p>
              </div>
            ))}
          </div>
          <p className="mt-1.5 text-[9px] leading-relaxed text-slate-600">
            数字为各表行数（0 = 未同步或上游未覆盖）。触发同步经桌面设置或 API；
            个股页「财务摘要」读取「指标」表。
          </p>
        </section>
      )}

      {detail && progressPct != null && (
        <section className="mb-4 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
          <div className="flex items-center justify-between text-xs text-slate-300">
            <span>{jobTitle(detail.stage)}</span>
            <span>{progressPct}%</span>
          </div>
          <div className="mt-2 h-1.5 overflow-hidden rounded-full bg-slate-800">
            <div
              className={`h-full rounded-full transition-all ${detail.status === 'failed' ? 'bg-rose-500' : 'bg-sky-500'}`}
              style={{ width: `${progressPct}%` }}
            />
          </div>
          {detail.error && <p className="mt-2 text-[11px] text-rose-400">{detail.error}</p>}
        </section>
      )}

      <section>
        <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">同步历史</h2>
        {loadErr && (
          <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
            {loadErr}
          </p>
        )}
        {jobs && jobs.length === 0 && (
          <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
            暂无同步记录 · 点击上方按钮发起首次同步
          </p>
        )}
        {jobs && jobs.length > 0 && (
          <ul className="space-y-2">
            {jobs.map(j => (
              <li key={j.id} className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
                <div className="flex items-center justify-between">
                  <span className="text-sm font-medium text-slate-200">{jobTitle(j.job_name)}</span>
                  {statusBadge(j.status)}
                </div>
                <div className="mt-1.5 flex items-center gap-3 text-[11px] text-slate-500">
                  <span>交易日 {j.trade_date ?? '—'}</span>
                  <span>
                    {fmtTime(j.started_at)}
                    {j.finished_at ? ` → ${fmtTime(j.finished_at)}` : ''}
                  </span>
                  {j.duration_s != null && <span>{j.duration_s}s</span>}
                </div>
                {j.error && (
                  <p className="mt-1.5 truncate text-[11px] text-rose-400" title={j.error}>
                    {j.error}
                  </p>
                )}
              </li>
            ))}
          </ul>
        )}
      </section>
    </PullToRefresh>
  )
}
