import { useCallback, useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { PullToRefresh, Toast } from 'antd-mobile'
import { pipelineApi } from '../api/pipeline'
import type { PipelineJobDetail, PipelineJobSummary } from '../api/pipeline'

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
  const pollRef = useRef<ReturnType<typeof setInterval> | null>(null)

  const load = useCallback(async () => {
    try {
      const resp = await pipelineApi.jobs()
      setJobs(resp.jobs)
      setLoadErr(null)
    } catch (e) {
      setLoadErr(errText(e))
    }
  }, [])

  useEffect(() => {
    void load()
    return () => {
      if (pollRef.current) clearInterval(pollRef.current)
    }
  }, [load])

  const stopPoll = () => {
    if (pollRef.current) {
      clearInterval(pollRef.current)
      pollRef.current = null
    }
  }

  const startPoll = (jobId: string) => {
    stopPoll()
    pollRef.current = setInterval(async () => {
      try {
        const d = await pipelineApi.jobDetail(jobId)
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
  }

  const triggerRun = async () => {
    if (running) return
    setRunning(true)
    try {
      const resp = await pipelineApi.runPostMarket()
      if (resp.reused) {
        Toast.show({ content: '当日任务已在运行/已完成（幂等复用）', duration: 2000 })
        setRunning(false)
        void load()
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
