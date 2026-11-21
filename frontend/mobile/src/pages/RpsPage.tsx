import { useMemo, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Flame, Snowflake } from 'lucide-react'
import { PullToRefresh, Segmented, SpinLoading } from 'antd-mobile'
import { AiAnalyzeCard } from '../components/AiAnalyzeCard'
import { rpsApi } from '../api/rps'
import type { RpsKind } from '../api/rps'

// 板块轮动页（mobile-rps 票）：桌面 RPS 轮动视图的移动形态。
// 后端 /api/rps/rotation 返回矩阵（dates 降序 × 各日板块 pct 降序）。
// 移动面两档：
//  - 当日强度榜（最新交易日 pct 降序，前 N）——「今天谁最强/最弱」；
//  - N 日累计（对同板块逐日 pct 求和）——「持续性」视角，**明示是逐日和，
//    不是官方 RPS 值**（RPS 是横截面百分位排名，本仓后端不下发该值）。
// 口径：pct 是比例（0.045 = +4.5%），展示 ×100；缺某日数据的概念在该日跳过
// （求和按实际出现天数，不按 N 除，避免臆造「均值」）。

const TOP_N = 20
const WINDOW_OPTIONS = [7, 14, 30] as const

function fmtPct(pct: number): string {
  const v = pct * 100
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

function toneOf(pct: number): string {
  if (pct > 0) return 'text-red-400'
  if (pct < 0) return 'text-emerald-400'
  return 'text-slate-400'
}

interface Row {
  name: string
  /** 当日（或窗口累计）比例 */
  pct: number
  /** 窗口内在场天数（累计模式用） */
  days: number
}

export default function RpsPage() {
  const [kind, setKind] = useState<RpsKind>('concept')
  const [windowDays, setWindowDays] = useState<number>(7)
  const [mode, setMode] = useState<'today' | 'window'>('today')

  const q = useQuery({
    queryKey: ['rps', kind, windowDays],
    queryFn: () => rpsApi.rotation({ days: windowDays, kind }),
    staleTime: 120_000,
  })

  const { latestDate, rows, total } = useMemo(() => {
    const d = q.data
    if (!d || d.dates.length === 0) return { latestDate: null, rows: [] as Row[], total: 0 }
    const latest = d.dates[0]
    if (mode === 'today') {
      const col = d.columns[latest] ?? []
      return {
        latestDate: latest,
        total: col.length,
        rows: col.slice(0, TOP_N).map(it => ({ name: it.name, pct: it.pct, days: 1 })),
      }
    }
    // 窗口累计：逐日 pct 求和（按实际出现天数计数，不以 N 归一）
    const acc = new Map<string, { sum: number; n: number }>()
    for (const date of d.dates) {
      for (const it of d.columns[date] ?? []) {
        const cur = acc.get(it.name) ?? { sum: 0, n: 0 }
        cur.sum += it.pct
        cur.n += 1
        acc.set(it.name, cur)
      }
    }
    const list: Row[] = Array.from(acc.entries())
      .map(([name, v]) => ({ name, pct: v.sum, days: v.n }))
      .sort((a, b) => b.pct - a.pct)
    return { latestDate: latest, total: list.length, rows: list.slice(0, TOP_N) }
  }, [q.data, mode])

  const gainers = rows.filter(r => r.pct > 0)
  const losers = [...rows].reverse().filter(r => r.pct < 0)

  return (
    <PullToRefresh onRefresh={async () => { await q.refetch() }}>
      <Segmented
        value={kind}
        onChange={v => setKind(v as RpsKind)}
        className="mb-2"
        options={[
          { value: 'concept', label: '概念' },
          { value: 'industry', label: '行业' },
        ]}
      />
      <Segmented
        value={mode}
        onChange={v => setMode(v as 'today' | 'window')}
        className="mb-2"
        options={[
          { value: 'today', label: '当日强度榜' },
          { value: 'window', label: 'N日累计' },
        ]}
      />
      <div className="mb-3 flex gap-1.5">
        {WINDOW_OPTIONS.map(d => (
          <button
            key={d}
            type="button"
            onClick={() => setWindowDays(d)}
            className={`flex-1 rounded-lg border py-1.5 text-[11px] ${
              windowDays === d
                ? 'border-sky-500/50 bg-sky-500/20 text-sky-300'
                : 'border-slate-700 bg-slate-900/60 text-slate-400'
            }`}
          >
            {d} 日
          </button>
        ))}
      </div>

      {q.isPending && <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>}
      {q.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {q.error?.message ?? '加载失败'}
        </p>
      )}

      {q.isSuccess && latestDate && (
        <>
          <p className="mb-2 px-1 text-[11px] text-slate-500">
            交易日 {latestDate} · {kind === 'concept' ? '概念' : '行业'} {total} 个
            {mode === 'window' ? ` · ${windowDays} 日窗口内实际在场天数计入` : ''}
            {` · 取前 ${Math.min(TOP_N, rows.length)}`}
          </p>

          {rows.length === 0 && (
            <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
              {mode === 'today' ? '当日无板块数据 · 先在「数据同步」拉取' : '窗口内无累计数据'}
            </p>
          )}

          {gainers.length > 0 && (
            <section className="mb-3">
              <h2 className="mb-1.5 flex items-center gap-1 px-1 text-[11px] font-medium text-red-400">
                <Flame size={12} /> 强势
              </h2>
              <ul className="space-y-1">
                {gainers.map((r, i) => (
                  <li key={r.name} className="flex items-center justify-between rounded-lg border border-slate-800 bg-slate-900/60 px-3 py-2">
                    <span className="flex min-w-0 items-center gap-2">
                      <span className="w-5 shrink-0 font-mono text-[10px] text-slate-600">{i + 1}</span>
                      <span className="truncate text-[13px] text-slate-200">{r.name}</span>
                    </span>
                    <span className="flex shrink-0 items-center gap-2">
                      {mode === 'window' && r.days < windowDays && (
                        <span className="text-[10px] text-slate-600">{r.days}/{windowDays}日</span>
                      )}
                      <span className={`font-mono text-[13px] ${toneOf(r.pct)}`}>{fmtPct(r.pct)}</span>
                    </span>
                  </li>
                ))}
              </ul>
            </section>
          )}

          {losers.length > 0 && (
            <section>
              <h2 className="mb-1.5 flex items-center gap-1 px-1 text-[11px] font-medium text-emerald-400">
                <Snowflake size={12} /> 弱势
              </h2>
              <ul className="space-y-1">
                {losers.map((r, i) => (
                  <li key={r.name} className="flex items-center justify-between rounded-lg border border-slate-800 bg-slate-900/60 px-3 py-2">
                    <span className="flex min-w-0 items-center gap-2">
                      <span className="w-5 shrink-0 font-mono text-[10px] text-slate-600">{i + 1}</span>
                      <span className="truncate text-[13px] text-slate-200">{r.name}</span>
                    </span>
                    <span className="flex shrink-0 items-center gap-2">
                      {mode === 'window' && r.days < windowDays && (
                        <span className="text-[10px] text-slate-600">{r.days}/{windowDays}日</span>
                      )}
                      <span className={`font-mono text-[13px] ${toneOf(r.pct)}`}>{fmtPct(r.pct)}</span>
                    </span>
                  </li>
                ))}
              </ul>
            </section>
          )}

          <p className="mt-3 px-1 text-[10px] leading-relaxed text-slate-600">
            {mode === 'today'
              ? '当日榜单按板块当日涨跌幅排序（后端已排序）。'
              : '「N日累计」为窗口内逐日涨跌幅之和——是持续性近似，不是官方 RPS 百分位排名（后端不下发该值）。'}
            {' '}得分标 {windowDays}日窗口内实际有数据的天数。
          </p>
        </>
      )}
      {/* AI 轮动解读（M62）：/api/rps/rotation-analyze 流式卡——kind 跟随页内切换 */}
      <div className="mt-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
        <p className="mb-2 text-[13px] font-medium text-slate-300">AI 轮动解读</p>
        <AiAnalyzeCard
          path="/api/rps/rotation-analyze"
          body={{ kind }}
          focusPlaceholder="可选：关注点（如 资金切向、持续性）"
        />
      </div>
    </PullToRefresh>
  )
}
