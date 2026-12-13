import { useMemo, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { Play, Search, Sparkles, Target } from 'lucide-react'
import { Button, PullToRefresh, SpinLoading, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import { evaluationColumnOptions } from '../api/extdata'
import { screenerApi } from '../api/screener'
import type { HitStatRow, ScreenerPreset, ScreenerResult, ScreenerRow } from '../api/screener'
import { fmtPrice, pctTone } from '../lib/format'
// M68 今日缓存投影：summary 条目归一 + 交叉命中（纯函数在 lib/screenerCache.ts，
// node:test 锁）；设计参考投资科学「执行记录」形态——当日结果秒开不再重跑。
import { crossStrategies, everSymbols, summaryEntries } from '../lib/screenerCache'
import { validateScreenerConditions } from '../lib/screenerConditions'

// 选股页（mobile-screener 票）：桌面选股页核心能力的移动形态。
//  - GET /api/screener/strategies → 25 个预设策略列表（内置/自定义、标签、
//    适用资产）；
//  - POST /api/screener/run_preset → 用默认参数跑策略，结果表展示核心指标；
//  - POST /api/screener/run（M46）→ 自定义条件选股：轻量条件构建器（字段+
//    比较符+阈值，多条件 AND），只列直觉明确的 6 字段，ratio 类按百分数
//    输入自动 ÷100（DSL 阈值口径：change_pct 0.05=+5%）。不做任意 DSL
//    表达式（跨列算术/函数）——那是策略引擎面，留桌面。
// 口径：change_pct/vol_ratio_5d 等为比例/倍数；name 可能 null（后端缺源如
// 实 null），此时显示代码不造假名（ADR-0003）。
//
// M16-P3 命中统计卡：GET /api/screener/hit-stats（策略 × 视野的 n/hit_rate/
// avg_excess）+ 手动结算按钮。红线：只呈现事实，不构成策略优劣评价、无自动
// 校准/加权面（免责行固定显示后端 disclaimer 原文）。

// ── M46 自定义条件构建器 ──────────────────────────────────────────

/** DSL 字段白名单（后端 ScreenerFields 支持的直觉明确子集）。ratio=true 表示
 *  后端阈值是比率（0.05=+5%），UI 收百分数输入后 ÷100 下发。 */
const CONDITION_FIELDS = [
  { field: 'change_pct', label: '涨跌幅', ratio: true, hint: '%（如 5 = 涨超5%）' },
  { field: 'close', label: '收盘价', ratio: false, hint: '元' },
  { field: 'amount', label: '成交额', ratio: false, hint: '元（如 500000000）' },
  { field: 'vol_ratio_5d', label: '量比(5日)', ratio: false, hint: '倍' },
  { field: 'rsi_14', label: 'RSI(14)', ratio: false, hint: '0–100' },
  { field: 'consecutive_limit_ups', label: '连板数', ratio: false, hint: '整数' },
] as const
const OPS = [
  { op: '>=', label: '≥' }, { op: '<=', label: '≤' },
  { op: '>', label: '>' }, { op: '<', label: '<' },
] as const

interface ConditionDraft { field: string; op: string; value: string }

interface RunFeedback {
  key: string
  status: 'running' | 'success' | 'error'
  message: string
}

function RunFeedbackNotice({ feedback, onViewResult }: {
  feedback: RunFeedback | null
  onViewResult: () => void
}) {
  if (!feedback) return null
  return (
    <div
      role={feedback.status === 'error' ? 'alert' : 'status'}
      aria-live={feedback.status === 'error' ? 'assertive' : 'polite'}
      className={`mt-2 rounded-lg border px-2 py-2 text-[11px] ${
        feedback.status === 'error'
          ? 'border-rose-500/30 bg-rose-500/10 text-rose-400'
          : 'border-sky-500/30 bg-sky-500/10 text-sky-300'
      }`}
    >
      <p>{feedback.message}</p>
      {feedback.status === 'success' && (
        <button
          type="button"
          onClick={onViewResult}
          className="mt-1 rounded border border-sky-500/40 px-2 py-1 text-sky-300"
        >
          查看结果
        </button>
      )}
    </div>
  )
}

// ── M16-P3 命中统计卡 ──────────────────────────────────────────────

function HitStatsCard() {
  const queryClient = useQueryClient()
  const statsQ = useQuery({
    queryKey: ['screener-hit-stats'],
    queryFn: () => screenerApi.hitStats(),
    staleTime: 60_000,
  })
  const [settling, setSettling] = useState(false)

  const settle = async () => {
    setSettling(true)
    try {
      const res = await screenerApi.settleHitStats()
      Toast.show({
        icon: 'success',
        content: `结算完成：新增 ${res.seeded} 条，推进 ${res.settled} 条`,
      })
      await queryClient.invalidateQueries({ queryKey: ['screener-hit-stats'] })
    } catch (e) {
      Toast.show({
        icon: 'fail',
        content: e instanceof ApiError ? e.message : e instanceof Error ? e.message : '结算失败',
      })
    } finally {
      setSettling(false)
    }
  }

  const stats = statsQ.data?.stats ?? []
  const grouped = useMemo(() => {
    const map = new Map<string, HitStatRow[]>()
    for (const row of stats) {
      const list = map.get(row.strategy_key) ?? []
      list.push(row)
      map.set(row.strategy_key, list)
    }
    return [...map.entries()]
  }, [stats])

  return (
    <section className="mb-4 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="flex items-center justify-between">
        <p className="flex items-center gap-1 text-sm font-medium text-slate-200">
          <Target size={13} /> 命中统计
        </p>
        <button
          type="button"
          disabled={settling}
          onClick={() => void settle()}
          className="rounded border border-slate-700 px-2 py-1 text-[10px] text-slate-400 disabled:opacity-50"
        >
          {settling ? '结算中…' : '立即结算'}
        </button>
      </div>
      {statsQ.isPending && (
        <div className="grid place-items-center py-4">
          <SpinLoading color="primary" style={{ width: 18, height: 18 }} />
        </div>
      )}
      {statsQ.isSuccess && stats.length === 0 && (
        <p className="mt-2 text-[11px] leading-relaxed text-slate-500">
          尚无结算记录。跑过选股后，命中标的会在 1/3/5/10 个交易日到期时自动回灌
          （前向收益 &gt; 0 记命中）；盘后管道亦会自动结算。
        </p>
      )}
      {grouped.map(([strategy, rows]) => (
        <div key={strategy} className="mt-2.5 border-t border-slate-800 pt-2 first:border-0">
          <p className="font-mono text-[11px] text-slate-300">{strategy}</p>
          <ul className="mt-1 space-y-0.5">
            {rows.map(row => (
              <li key={row.horizon} className="flex items-center justify-between text-[10px] text-slate-500">
                <span>{row.horizon} 日</span>
                <span className="font-mono">
                  n={row.n} · {row.hit_rate != null ? `命中 ${(row.hit_rate * 100).toFixed(1)}%` : '命中 —'}
                  {row.avg_excess_pct != null && (
                    <span className={row.avg_excess_pct > 0 ? ' text-emerald-400' : ' text-rose-400'}>
                      {' '}超额 {row.avg_excess_pct > 0 ? '+' : ''}{row.avg_excess_pct.toFixed(2)}%
                    </span>
                  )}
                </span>
              </li>
            ))}
          </ul>
        </div>
      ))}
      {statsQ.data && (
        <p className="mt-2.5 border-t border-slate-800 pt-2 text-[9px] leading-relaxed text-slate-600">
          {statsQ.data.disclaimer}
          {statsQ.data.latest_settled_at && (
            <> · 上次结算 {new Date(statsQ.data.latest_settled_at).toLocaleString('zh-CN')}</>
          )}
        </p>
      )}
    </section>
  )
}

const ASSET_LABEL: Record<string, string> = { stock: '股票', etf: 'ETF' }

// ── M68 今日缓存卡（投资科学「执行记录」形态）：后端每次成功 run 落快照，
// cached-summary/cached-result 读回（按用户隔离）——点条目秒开当日结果，
// 不再重跑 30s+。空态如实（当日无运行记录）。 ──────────────────────────

function CachedCard({ expandedKey, onToggle }: { expandedKey: string | null; onToggle: (key: string | null) => void }) {
  const summaryQ = useQuery({
    queryKey: ['screener-cached', 'summary'],
    queryFn: screenerApi.cachedSummary,
    staleTime: 60_000,
  })
  const key = expandedKey
  const resultQ = useQuery({
    queryKey: ['screener-cached', 'result', key],
    queryFn: () => screenerApi.cachedResult(key as string),
    enabled: key != null,
    staleTime: 60_000,
  })
  const entries = useMemo(() => summaryEntries(summaryQ.data), [summaryQ.data])
  const cached = resultQ.data
  const cross = useMemo(() => crossStrategies(cached, key), [cached, key])
  const ever = useMemo(() => everSymbols(cached), [cached])
  const updated = summaryQ.data?.updated_at

  return (
    <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="flex items-center justify-between">
        <p className="text-[13px] font-medium text-slate-200">今日缓存 · 秒开结果</p>
        {summaryQ.data?.as_of && (
          <span className="font-mono text-[10px] text-slate-500">
            {summaryQ.data.as_of}
            {updated ? ` · ${new Date(updated).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })}` : ''}
          </span>
        )}
      </div>
      {summaryQ.isPending && (
        <p className="py-2 text-[11px] text-slate-600">加载缓存…</p>
      )}
      {!summaryQ.isPending && entries.length === 0 && (
        <p className="py-2 text-[11px] leading-relaxed text-slate-500">
          当日尚无运行记录——跑一次选股（预设或自定义）后，当日结果可在这里秒开
        </p>
      )}
      {entries.length > 0 && (
        <div className="mt-2 space-y-1">
          {entries.map(e => (
            <div key={e.strategyKey}>
              <button
                type="button"
                onClick={() => onToggle(key === e.strategyKey ? null : e.strategyKey)}
                className="flex w-full items-center justify-between rounded-lg bg-slate-900/70 px-2 py-1.5 text-left active:bg-slate-800"
              >
                <span className="min-w-0 truncate font-mono text-[11px] text-slate-300">{e.strategyKey}</span>
                <span className="ml-2 shrink-0 text-[10px] text-slate-500">
                  最新 <span className="font-mono text-slate-200">{e.total}</span>
                  {e.everCount > e.total && (
                    <> · 当日并集 <span className="font-mono text-amber-300">{e.everCount}</span></>
                  )}
                  <span className="ml-1">{key === e.strategyKey ? '▲' : '▼'}</span>
                </span>
              </button>
              {key === e.strategyKey && (
                <div className="mt-1.5 border-t border-slate-800 pt-1.5">
                  {resultQ.isPending && <p className="py-2 text-center text-[11px] text-slate-600">读取快照…</p>}
                  {resultQ.isError && (
                    <p className="text-[11px] text-rose-400/80">{resultQ.error?.message ?? '读取失败'}</p>
                  )}
                  {cached?.result == null && resultQ.isSuccess && (
                    <p className="py-2 text-[11px] text-slate-500">该策略当日快照已不在缓存（次日或被清理）</p>
                  )}
                  {cached?.result && (
                    <>
                      <p className="mb-1.5 text-[10px] text-slate-500">
                        数据日 {cached.result.as_of ?? '—'} · 快照 {cached.result.total} 只 · 命中耗时{' '}
                        {cached.result.elapsed_ms}ms
                        {ever.length > cached.result.total && (
                          <> · 当日并集 {ever.length} 只（含历史运行）</>
                        )}
                      </p>
                      <ul className="space-y-1.5">
                        {cached.result.rows.slice(0, 50).map(r => (
                          <ResultRow key={r.symbol} row={r} cross={cross[r.symbol]} />
                        ))}
                      </ul>
                      {cached.result.rows.length > 50 && (
                        <p className="mt-1.5 text-center text-[10px] text-slate-600">
                          仅显示前 50 只（快照共 {cached.result.total} 只）
                        </p>
                      )}
                    </>
                  )}
                </div>
              )}
            </div>
          ))}
        </div>
      )}
    </section>
  )
}

function ResultRow({ row, cross }: { row: ScreenerRow; cross?: string[] }) {
  const pct = row.change_pct != null ? row.change_pct * 100 : null
  const name = row.name ?? row.symbol.slice(0, 6)
  return (
    <li className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="flex items-center justify-between">
        <Link to={`/stock-detail?symbol=${encodeURIComponent(row.symbol)}`} className="min-w-0">
          <p className="truncate text-sm font-medium text-slate-100">
            {name}
            {row.name == null && <span className="ml-1 text-[10px] text-slate-600">(代码)</span>}
          </p>
          <p className="mt-0.5 font-mono text-[10px] text-slate-600">{row.symbol}</p>
        </Link>
        <div className="text-right">
          <p className="font-mono text-sm text-slate-100">{fmtPrice(row.close)}</p>
          <p className={`font-mono text-xs ${pctTone(pct)}`}>
            {pct != null ? `${pct > 0 ? '+' : ''}${pct.toFixed(2)}%` : '—'}
          </p>
        </div>
      </div>
      <div className="mt-2 flex flex-wrap gap-x-3 gap-y-1 text-[10px] text-slate-500">
        {row.vol_ratio_5d != null && <span>量比 <span className="font-mono text-slate-300">{row.vol_ratio_5d.toFixed(2)}</span></span>}
        {row.turnover_rate != null && <span>换手 <span className="font-mono text-slate-300">{(row.turnover_rate * 100).toFixed(2)}%</span></span>}
        {row.rsi_14 != null && <span>RSI14 <span className="font-mono text-slate-300">{row.rsi_14.toFixed(1)}</span></span>}
        {row.consecutive_limit_ups > 0 && <span className="text-red-400">{row.consecutive_limit_ups}连板</span>}
        {cross?.map(id => (
          <span key={id} className="rounded border border-amber-500/30 px-1.5 py-px text-[9px] text-amber-300">
            亦命中 {id}
          </span>
        ))}
      </div>
    </li>
  )
}

export default function ScreenerPage() {
  const presetsQ = useQuery({ queryKey: ['screener-presets'], queryFn: screenerApi.strategies, staleTime: 600_000 })
  const [q, setQ] = useState('')
  const [asset, setAsset] = useState<string>('all')
  const [running, setRunning] = useState<string | null>(null)
  const [result, setResult] = useState<ScreenerResult | null>(null)
  const [feedback, setFeedback] = useState<RunFeedback | null>(null)
  const runningRef = useRef(false)
  const resultRef = useRef<HTMLElement | null>(null)
  const conditionRefs = useRef<(HTMLInputElement | null)[]>([])
  const [validationAttempted, setValidationAttempted] = useState(false)
  // M46 自定义条件面板
  const [customOpen, setCustomOpen] = useState(false)
  // M141 扩展列选项（时序表声明字段，合成列名直入 DSL）：面板首次展开时惰性
  // 拉取（不常开自定义面板的用户零请求）；失败静默空组（构建器主路径不阻断）
  const [extFields, setExtFields] = useState<{ field: string; label: string }[]>([])
  const extLoadedRef = useRef(false)
  const toggleCustom = () => {
    setCustomOpen(v => {
      const next = !v
      if (next && !extLoadedRef.current) {
        extLoadedRef.current = true
        evaluationColumnOptions().then(setExtFields).catch(() => setExtFields([]))
      }
      return next
    })
  }
  // M68 今日缓存展开的策略 key（null=收起）
  const [cachedKey, setCachedKey] = useState<string | null>(null)
  const queryClient = useQueryClient()
  const [drafts, setDrafts] = useState<ConditionDraft[]>([
    { field: 'change_pct', op: '>=', value: '' },
  ])

  const presets = presetsQ.data?.presets ?? []
  const visible = useMemo(() => {
    const kw = q.trim().toLowerCase()
    return presets.filter(p => {
      if (asset !== 'all' && !p.asset_types.includes(asset)) return false
      if (kw && !`${p.id} ${p.name} ${p.description} ${p.tags.join(' ')}`.toLowerCase().includes(kw)) return false
      return true
    })
  }, [presets, q, asset])

  const validation = validateScreenerConditions(drafts, [
    ...CONDITION_FIELDS,
    ...extFields.map(field => ({ ...field, ratio: false })),
  ])
  const emptyConditions = validation.firstFilledIndex < 0
  const viewResult = () => {
    resultRef.current?.focus({ preventScroll: true })
    resultRef.current?.scrollIntoView({ block: 'start', behavior: 'smooth' })
  }

  const execute = async (key: string, request: () => Promise<ScreenerResult>) => {
    if (runningRef.current) return
    runningRef.current = true
    setRunning(key)
    setFeedback({ key, status: 'running', message: '运行中，请稍候…' })
    setResult(null)
    try {
      const r = await request()
      setResult(r)
      setFeedback({
        key, status: 'success',
        message: r.total === 0 ? '运行完成，本次无标的命中' : `运行完成，命中 ${r.total} 只`,
      })
      // M68：预设/自定义成功运行均落快照 → 缓存卡刷新。
      void queryClient.invalidateQueries({ queryKey: ['screener-cached'] })
    } catch (e) {
      const message = e instanceof ApiError || e instanceof Error ? e.message : '运行失败，请稍后重试'
      setFeedback({ key, status: 'error', message })
    } finally {
      runningRef.current = false
      setRunning(null)
    }
  }

  const run = (p: ScreenerPreset) => {
    const at = asset !== 'all' && p.asset_types.includes(asset)
      ? asset
      : p.asset_types.includes('stock') ? 'stock' : p.asset_types[0]
    return execute(p.id, () => screenerApi.runPreset(p.id, at))
  }

  const runCustom = () => {
    if (runningRef.current) return
    setValidationAttempted(true)
    if (emptyConditions || validation.issues.length > 0) {
      const index = validation.issues[0]?.index ?? 0
      conditionRefs.current[index]?.focus()
      Toast.show({ content: emptyConditions ? '至少填写一条数值条件' : `请修正第 ${index + 1} 项条件`, position: 'top' })
      return
    }
    return execute('__custom__', () => screenerApi.runConditions(validation.conditions, {
      orderBy: '-change_pct', limit: 50,
      ...(asset !== 'all' ? { assetType: asset } : {}),
    }))
  }

  const patchDraft = (i: number, patch: Partial<ConditionDraft>) =>
    setDrafts(prev => prev.map((d, idx) => idx === i ? { ...d, ...patch } : d))

  return (
    <PullToRefresh onRefresh={async () => { await presetsQ.refetch() }}>
      <div className="mb-3 flex items-center gap-2 rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2">
        <Search size={14} className="shrink-0 text-slate-500" />
        <input
          value={q}
          onChange={e => setQ(e.target.value)}
          placeholder="搜索策略名称 / 标签"
          className="min-w-0 flex-1 bg-transparent text-sm text-slate-100 outline-none placeholder:text-slate-600"
        />
      </div>

      {/* M68 今日缓存卡（投资科学「执行记录」形态）——在搜索栏与自定义面板之间 */}
      <CachedCard expandedKey={cachedKey} onToggle={setCachedKey} />

      {/* M46 自定义条件面板（默认收起，DSL 子集构建器） */}
      <div className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60">
        <button
          type="button"
          onClick={() => toggleCustom()}
          className="flex w-full items-center justify-between px-3 py-2.5 text-left"
        >
          <span className="text-[13px] font-medium text-slate-200">自定义条件选股</span>
          <span className="text-[10px] text-sky-400">{customOpen ? '收起 ▲' : '展开 ▼'}</span>
        </button>
        {customOpen && (
          <div className="space-y-2 border-t border-slate-800 px-3 py-2.5">
            {drafts.map((d, i) => {
              const meta = CONDITION_FIELDS.find(f => f.field === d.field)
              const issue = validationAttempted ? validation.issues.find(issue => issue.index === i) : undefined
              const missing = validationAttempted && emptyConditions && i === 0
              const errorId = `screener-condition-error-${i}`
              return (
                <div key={i} className="rounded-lg bg-slate-900 px-2 py-2">
                  <div className="flex gap-1.5">
                    <select
                      value={d.field}
                      onChange={e => patchDraft(i, { field: e.target.value })}
                      className="min-w-0 flex-1 rounded border border-slate-700 bg-slate-950 px-1.5 py-1 text-[11px] text-slate-200"
                    >
                      {CONDITION_FIELDS.map(f => (
                        <option key={f.field} value={f.field}>{f.label}</option>
                      ))}
                      {extFields.length > 0 && (
                        <optgroup label="扩展列（时序表）">
                          {extFields.map(f => (
                            <option key={f.field} value={f.field}>{f.label}</option>
                          ))}
                        </optgroup>
                      )}
                    </select>
                    <select
                      value={d.op}
                      onChange={e => patchDraft(i, { op: e.target.value })}
                      className="w-12 rounded border border-slate-700 bg-slate-950 px-1 py-1 text-[11px] text-slate-200"
                    >
                      {OPS.map(o => <option key={o.op} value={o.op}>{o.label}</option>)}
                    </select>
                    <input
                      id={`screener-condition-value-${i}`}
                      ref={element => { conditionRefs.current[i] = element }}
                      aria-label={`第 ${i + 1} 项阈值`}
                      aria-invalid={Boolean(issue || missing)}
                      aria-describedby={issue || missing ? errorId : undefined}
                      value={d.value}
                      onChange={e => patchDraft(i, { value: e.target.value })}
                      placeholder={meta?.hint ?? '数值'}
                      inputMode="decimal"
                      className="w-24 rounded border border-slate-700 bg-slate-950 px-1.5 py-1 text-[11px] text-slate-100 outline-none placeholder:text-slate-700"
                    />
                    {drafts.length > 1 && (
                      <button
                        type="button"
                        onClick={() => setDrafts(prev => prev.filter((_, idx) => idx !== i))}
                        className="px-1 text-[11px] text-rose-400"
                      >×</button>
                    )}
                  </div>
                  {(issue || missing) && (
                    <p id={errorId} role="alert" className="mt-1 text-[11px] text-rose-400">
                      {missing ? '至少填写一条数值条件（0 也可用）' :
                        `第 ${i + 1} 项（${issue?.label}）：${issue?.reason === 'invalid-number'
                          ? '请输入有限数值' : issue?.reason === 'invalid-field' ? '请重新选择字段' : '请重新选择比较符'}`}
                    </p>
                  )}
                </div>
              )
            })}
            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={() => setDrafts(prev => [...prev, { field: 'vol_ratio_5d', op: '>=', value: '' }])}
                className="rounded border border-slate-700 px-2 py-1 text-[10px] text-slate-400"
              >+ 加条件（AND）</button>
              <Button
                size="mini"
                color="primary"
                loading={running === '__custom__'}
                disabled={running != null}
                onClick={() => void runCustom()}
              >运行</Button>
            </div>
            <RunFeedbackNotice feedback={feedback?.key === '__custom__' ? feedback : null} onViewResult={viewResult} />
            <p className="text-[10px] leading-relaxed text-slate-600">
              多条件 AND 合并；涨跌幅填百分数（5 = +5%，自动换算为 DSL 比率）；空值条件忽略，已填非法值须修正，0 可用。只呈现事实，不构成投资建议。
            </p>
          </div>
        )}
      </div>

      <div className="mb-3 flex gap-1.5">
        {[['all', '全部'], ['stock', '股票'], ['etf', 'ETF']].map(([v, label]) => (
          <button
            key={v}
            type="button"
            onClick={() => setAsset(v)}
            className={`flex-1 rounded-lg border py-1.5 text-[11px] ${
              asset === v
                ? 'border-sky-500/50 bg-sky-500/20 text-sky-300'
                : 'border-slate-700 bg-slate-900/60 text-slate-400'
            }`}
          >
            {label}
          </button>
        ))}
      </div>

      {result && (
        <section ref={resultRef} tabIndex={-1} aria-label="选股结果" className="mb-4 scroll-mt-4 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
          <div className="flex items-center justify-between">
            <div>
              <p className="flex items-center gap-1 text-sm font-medium text-emerald-400">
                <Sparkles size={13} /> {result.strategy}
              </p>
              <p className="mt-1 text-[11px] text-slate-500">
                数据日 {result.as_of ?? '—'} · 命中 {result.total} 只 · 后端 {result.elapsed_ms}ms
              </p>
            </div>
            <button
              type="button"
              onClick={() => { setResult(null); setFeedback(null) }}
              className="rounded border border-slate-700 px-2 py-1 text-[10px] text-slate-500"
            >
              收起
            </button>
          </div>
          {result.total === 0 && (
            <p className="mt-3 text-xs text-slate-400">本次无标的命中，可调整条件或尝试其他策略。</p>
          )}
          {result.rows.length > 0 && (
            <ul className="mt-3 space-y-1.5">
              {result.rows.slice(0, 50).map(r => <ResultRow key={r.symbol} row={r} />)}
            </ul>
          )}
          {result.rows.length > 50 && (
            <p className="mt-2 text-center text-[10px] text-slate-600">仅显示前 50 只（共 {result.total} 只）</p>
          )}
        </section>
      )}

      <HitStatsCard />

      <p className="mb-2 px-1 text-[11px] text-slate-500">预设策略 {visible.length} 个 · 点「运行」按默认参数选股</p>
      {presetsQ.isPending && <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>}
      {presetsQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {presetsQ.error?.message ?? '加载失败'}
        </p>
      )}
      {presetsQ.isSuccess && visible.length === 0 && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          无匹配策略 · 换个关键词或资产类型
        </p>
      )}

      <ul className="space-y-2">
        {visible.map(p => (
          <li key={p.id} className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
            <div className="flex items-start justify-between gap-2">
              <div className="min-w-0">
                <p className="truncate text-sm font-medium text-slate-100">{p.name}</p>
                <p className="mt-0.5 line-clamp-2 text-[11px] leading-relaxed text-slate-500">{p.description}</p>
                <div className="mt-1.5 flex flex-wrap gap-1">
                  {p.asset_types.map(a => (
                    <span key={a} className="rounded border border-slate-700 px-1.5 py-0.5 text-[9px] text-slate-500">
                      {ASSET_LABEL[a] ?? a}
                    </span>
                  ))}
                  {p.tags.slice(0, 3).map(t => (
                    <span key={t} className="rounded border border-sky-500/30 bg-sky-500/10 px-1.5 py-0.5 text-[9px] text-sky-400">
                      {t}
                    </span>
                  ))}
                </div>
              </div>
              <button
                type="button"
                disabled={running != null}
                onClick={() => void run(p)}
                className="flex shrink-0 items-center gap-1 rounded-lg border border-emerald-500/40 bg-emerald-500/15 px-2.5 py-1.5 text-[11px] text-emerald-300 active:bg-emerald-500/25 disabled:opacity-50"
              >
                {running === p.id ? <SpinLoading color="primary" style={{ width: 12, height: 12 }} /> : <Play size={11} />}
                {running === p.id ? '运行中' : '运行'}
              </button>
            </div>
            <RunFeedbackNotice feedback={feedback?.key === p.id ? feedback : null} onViewResult={viewResult} />
          </li>
        ))}
      </ul>

      <p className="mt-3 px-1 text-[10px] leading-relaxed text-slate-600">
        按预设默认参数选股（全市场）；移动端支持基础条件选股，复杂 DSL 与策略参数调节请用桌面端。结果 name 缺失时如实显示代码。
      </p>
    </PullToRefresh>
  )
}
