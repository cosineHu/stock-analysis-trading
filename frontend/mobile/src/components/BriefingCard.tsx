import { Link } from 'react-router-dom'
import { useQuery } from '@tanstack/react-query'
import { FileText, Flame, Gauge, Radar, Target } from 'lucide-react'
import { aiApi } from '../api/ai'
import { decisionApi } from '../api/decision'
import { levelsApi } from '../api/levels'
import type { PriceLevel } from '../api/levels'
import { monitorApi } from '../api/monitor'
import { recapApi } from '../api/recap'
import { watchApi } from '../api/watch'
import type { MarketOverview } from '../api/market'
import { fmtPrice } from '../lib/format'

// 今日决策简报卡（M11-P3 票）：DSA 决策仪表盘四段式的移动形态，挂首页
// 阶段横幅之下。四段：
//   ① 核心结论 —— 阶段横幅承担（PhaseBanner），卡头显示综合分引用；
//   ② 数据面   —— 首页 overview 既有数据一行（prop 直传，不重复请求）；
//   ③ 情报面   —— AI 日报今日有无 / 龙虎榜机构合计 / 今日监控命中计数；
//   ④ 作战卡   —— 三类触发行：自选关键价位（|距价|<2%）/ 今日监控命中 /
//                 今日决策信号（DSA battle_plan 语义：价位即行动）。
// 证据链（VT 语义）：每行带来源徽章（价位/监控/决策），来源本身即证据；
// 任一源失败该段如实「—」不造数；决策信号本地无 AI 报告 → 不渲染该类行。
// levels 扫描上限 20 只（列表序 = 自选序），页脚明示。

const NEAR_PCT = 2 // 关键价位贴近阈值（%）
const LEVELS_SCAN_MAX = 20

function fmtInt(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return Math.round(v).toLocaleString('zh-CN')
}

/** 自选 × 关键价位扫描：批量取 levels（复用 ['stock-levels'] 缓存），挑距 close 最近的价位。 */
async function scanLevels(symbols: string[]) {
  const results = await Promise.all(
    symbols.map(async s => {
      try {
        const lv = await levelsApi.get(s)
        if (lv.close == null) return null
        const flat: PriceLevel[] = Object.values(lv.levels).flat()
        let best: { lv: PriceLevel; dist: number } | null = null
        for (const row of flat) {
          const dist = ((row.value - lv.close) / lv.close) * 100
          if (Math.abs(dist) > NEAR_PCT) continue
          if (!best || Math.abs(dist) < Math.abs(best.dist)) best = { lv: row, dist }
        }
        return best ? { symbol: s, close: lv.close, ...best } : null
      } catch {
        return null // 单只失败不影响其余（如如实缺卡）
      }
    }),
  )
  return results.filter(Boolean) as { symbol: string; close: number; lv: PriceLevel; dist: number }[]
}

function TriggerRow({
  badge,
  badgeCls,
  children,
  symbol,
}: {
  badge: string
  badgeCls: string
  children: React.ReactNode
  symbol?: string
}) {
  const inner = (
    <div className="flex items-center gap-2 py-1">
      <span className={`shrink-0 rounded px-1.5 py-0.5 text-[9px] leading-none ${badgeCls}`}>{badge}</span>
      <div className="min-w-0 flex-1 truncate text-[11px] text-slate-300">{children}</div>
    </div>
  )
  return symbol ? (
    <Link to={`/stock-detail?symbol=${encodeURIComponent(symbol)}`}>{inner}</Link>
  ) : (
    inner
  )
}

export default function BriefingCard({ data }: { data: MarketOverview }) {
  const watchQ = useQuery({ queryKey: ['watchlist-entries'], queryFn: watchApi.list, staleTime: 120_000 })
  const watchSymbols = (watchQ.data?.symbols ?? []).map(e => e.symbol)

  // 作战卡·关键价位：自选前 20 只批量扫描（单只失败降级 null，不影响其余）
  const levelsQ = useQuery({
    queryKey: ['briefing-levels', watchSymbols.slice(0, LEVELS_SCAN_MAX).join(',')],
    queryFn: () => scanLevels(watchSymbols.slice(0, LEVELS_SCAN_MAX)),
    enabled: watchSymbols.length > 0,
    staleTime: 600_000,
  })

  // 情报面/作战卡·今日监控命中
  const alertsQ = useQuery({
    queryKey: ['briefing-alerts'],
    queryFn: () => monitorApi.listAlerts({ days: 1, limit: 200 }),
    staleTime: 120_000,
    retry: false,
  })
  const todayAlerts = (alertsQ.data?.alerts ?? []).filter(a => a.symbol)

  // 作战卡·今日决策信号（本地无 AI 报告 → [] 如实）
  const decisionQ = useQuery({
    queryKey: ['briefing-decision'],
    queryFn: () => decisionApi.list(50),
    staleTime: 600_000,
    retry: false,
  })
  const latestDate = (decisionQ.data?.signals ?? [])
    .map(s => s.trade_date)
    .sort()
    .at(-1)
  const todaySignals = (decisionQ.data?.signals ?? []).filter(s => s.trade_date === latestDate)

  // 作战卡·自选登上龙虎榜（DSA 情报面语义：上榜=异动证据，净买额方向即行文案；
  // thscode null 的转债/B股不匹配自选代码——如实跳过，不造代码）
  const dragonQ = useQuery({
    queryKey: ['briefing-dragon'],
    queryFn: () => recapApi.dragonTiger(),
    staleTime: 600_000,
    retry: false,
  })
  const dragonHits = (dragonQ.data?.all.stock_items ?? []).filter(
    it => it.thscode != null && watchSymbols.includes(it.thscode),
  )

  // 情报面·AI 日报今日有无（只取最新一条比对日期）
  const dailyQ = useQuery({
    queryKey: ['briefing-daily'],
    queryFn: () => aiApi.reports(0, 1),
    staleTime: 600_000,
    retry: false,
  })
  const dailyToday = dailyQ.data?.items?.[0]?.trade_date === data.as_of

  const asOf = data.as_of
  const total = data.breadth?.total ?? 0

  return (
    <section className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="mb-2 flex items-center justify-between">
        <h2 className="text-[13px] font-medium text-slate-300">{asOf} 决策简报</h2>
        <Link to="/regime" className="text-[10px] text-sky-400">
          环境详情 →
        </Link>
      </div>

      {/* ② 数据面（一行，来自首页 overview 既有数据） */}
      <div className="mb-2 flex flex-wrap gap-1.5 text-[10px]">
        <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          <span className="text-red-400">↑{fmtInt(data.breadth?.up)}</span>{' '}
          <span className="text-emerald-400">↓{fmtInt(data.breadth?.down)}</span> / {fmtInt(total)}
        </span>
        <span className="rounded bg-red-500/10 px-1.5 py-0.5 text-red-400">
          涨停 {data.limit?.limit_up ?? 0}
        </span>
        <span className="rounded bg-emerald-500/10 px-1.5 py-0.5 text-emerald-400">
          跌停 {data.limit?.limit_down ?? 0}
        </span>
        <Link to="/limit-ladder" className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          梯队峰值 {data.limit?.tiers?.length ? `${Math.max(...data.limit.tiers.map(t => t.boards))}板` : '—'}
        </Link>
      </div>

      {/* ③ 情报面 */}
      <div className="mb-2 flex flex-wrap gap-1.5 text-[10px]">
        <Link to="/daily" className="flex items-center gap-1 rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          <FileText className="h-3 w-3" />
          AI 日报 {dailyQ.isLoading ? '…' : dailyToday ? '今日已生成' : '今日未生成'}
        </Link>
        <Link to="/recap" className="flex items-center gap-1 rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          龙虎榜 · 复盘数据
        </Link>
        <Link to="/alerts" className="flex items-center gap-1 rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          <Radar className="h-3 w-3" />
          今日监控命中 {alertsQ.isError ? '—' : fmtInt(todayAlerts.length)}
        </Link>
      </div>

      {/* ④ 作战卡 */}
      <div className="border-t border-slate-800/60 pt-1.5">
        <p className="mb-1 flex items-center gap-1 text-[10px] tracking-wider text-slate-500">
          <Target className="h-3 w-3" /> 作战卡 · 今日触发
        </p>
        {(levelsQ.isPending || watchQ.isPending) && levelsQ.fetchStatus !== 'idle' && (
          <p className="py-1 text-[11px] text-slate-600">扫描中…</p>
        )}
        {(levelsQ.data?.length ?? 0) + todayAlerts.length + todaySignals.length + dragonHits.length === 0 &&
        levelsQ.isFetched &&
        alertsQ.isFetched &&
        dragonQ.isFetched ? (
          <p className="py-1.5 text-[11px] text-slate-600">
            今日无触发
            {watchSymbols.length > 0
              ? ` · 自选 ${Math.min(watchSymbols.length, LEVELS_SCAN_MAX)} 只均未贴近关键价位（±${NEAR_PCT}%）且未上榜`
              : ' · 自选为空'}
            {decisionQ.isFetched && (decisionQ.data?.signals ?? []).length === 0 ? ' · 暂无决策信号' : ''}
          </p>
        ) : (
          <div className="divide-y divide-slate-800/40">
            {(levelsQ.data ?? []).slice(0, 5).map(r => (
              <TriggerRow
                key={`lv-${r.symbol}`}
                badge="价位"
                badgeCls="bg-sky-500/15 text-sky-400"
                symbol={r.symbol}
              >
                <span className="font-mono">{r.symbol.slice(0, 6)}</span>{' '}
                {r.dist >= 0 ? '上方压力' : '下方支撑'}{' '}
                <span className="font-mono text-slate-100">{fmtPrice(r.lv.value)}</span>
                <span className={`font-mono ml-1 ${r.dist >= 0 ? 'text-rose-400/80' : 'text-emerald-400/80'}`}>
                  {r.dist >= 0 ? '+' : ''}{r.dist.toFixed(1)}%
                </span>
                <span className="ml-1 text-slate-600">{r.lv.label}</span>
              </TriggerRow>
            ))}
            {dragonHits.slice(0, 3).map(it => (
              <TriggerRow
                key={`dg-${it.ticker}`}
                badge="龙虎"
                badgeCls="bg-orange-500/15 text-orange-400"
                symbol={it.thscode ?? undefined}
              >
                <span className="font-mono">{it.ticker}</span> {it.name} · 净买{' '}
                <span className={`font-mono ${it.net_value >= 0 ? 'text-red-400' : 'text-emerald-400'}`}>
                  {it.net_value >= 0 ? '+' : '−'}{(Math.abs(it.net_value) / 1e8).toFixed(2)}亿
                </span>
                <span className="ml-1 text-slate-600">榜{it.hot_rank ?? '—'}</span>
              </TriggerRow>
            ))}
            {todaySignals.slice(0, 3).map(s => (
              <TriggerRow
                key={`ds-${s.id}`}
                badge="决策"
                badgeCls="bg-fuchsia-500/15 text-fuchsia-400"
                symbol={s.symbol}
              >
                <span className="font-mono">{s.symbol.slice(0, 6)}</span> {s.action} · 评分 {s.score} ·
                止损 {fmtPrice(s.stop_price)} / 目标 {fmtPrice(s.target_price_1)}
                {s.stop_backfilled && <span className="ml-1 text-slate-600">（止损回填）</span>}
              </TriggerRow>
            ))}
            {todayAlerts.slice(0, 5).map((a, i) => (
              <TriggerRow
                key={`al-${a.ts}-${i}`}
                badge="监控"
                badgeCls="bg-amber-500/15 text-amber-400"
                symbol={a.symbol}
              >
                {a.name ?? a.symbol} · {a.message}
              </TriggerRow>
            ))}
          </div>
        )}
        {(watchSymbols.length ?? 0) > LEVELS_SCAN_MAX && (
          <p className="mt-0.5 text-[9px] text-slate-600">
            关键价位扫描仅覆盖自选前 {LEVELS_SCAN_MAX} 只
          </p>
        )}
      </div>

      <p className="mt-1.5 flex items-center gap-1 text-[9px] text-slate-600">
        <Gauge className="h-3 w-3" />
        综合 {data.emotion?.label ?? '—'} · 应对提示为周期语义非投资建议
        <Flame className="ml-1 h-3 w-3" />
        触发行点击进个股详情
      </p>
    </section>
  )
}
