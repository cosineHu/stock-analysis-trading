import { useState } from 'react'
import { Link } from 'react-router-dom'
import { useQuery } from '@tanstack/react-query'
import {
  ArrowDownRight,
  ArrowUpRight,
  CalendarClock,
  Flame,
  RefreshCw,
  Tags,
  TriangleAlert,
} from 'lucide-react'
import { SpinLoading } from 'antd-mobile'
import { ApiError } from '../api/client'
import { marketApi, type MarketOverview, type TopStock } from '../api/market'
import { fmtPct, fmtPrice, pctTone } from '../lib/format'

// 市场全景首页（mobile-capabilities 票，tab1）：GET /api/overview/market 单请求
// 聚合（60s 轮询）。移动布局镜像上游 market_overview_builder 语义——指数条/情绪
// 温度计/广度堆叠条/涨跌分布 8 分带/连板梯队预览/TOP 榜单段控/入口磁贴。
// 零编造：缺料「—」，zero-shape（冷启动/空分区）如实空态。

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

/** 元 → 亿元（两位小数）；缺料 —。 */
function fmtAmountYi(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${(v / 1e8).toFixed(2)}亿`
}

function SectionCard({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <section className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <h2 className="mb-2 text-[13px] font-medium text-slate-300">{title}</h2>
      {children}
    </section>
  )
}

function IndexCards({ data }: { data: MarketOverview }) {
  return (
    <div className="-mx-4 flex gap-2 overflow-x-auto px-4 pb-1">
      {data.indices.map(idx => (
        <div
          key={idx.symbol}
          className="min-w-[7.5rem] shrink-0 rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2"
        >
          <div className="truncate text-[11px] text-slate-400">{idx.name}</div>
          <div className={`font-mono text-base font-medium ${pctTone(idx.change_pct)}`}>
            {fmtPrice(idx.last_price)}
          </div>
          <div className={`font-mono text-[11px] ${pctTone(idx.change_pct)}`}>
            {fmtPct(idx.change_pct)}
          </div>
        </div>
      ))}
    </div>
  )
}

function EmotionStrip({ data }: { data: MarketOverview }) {
  const score = data.emotion?.score ?? null
  const limit = data.limit
  return (
    <SectionCard title={`市场情绪 · ${data.emotion?.label ?? '—'}`}>
      <div className="mb-2 flex items-center gap-2">
        <div className="h-2 flex-1 overflow-hidden rounded-full bg-slate-800">
          <div
            className="h-full rounded-full bg-gradient-to-r from-sky-500 via-amber-400 to-rose-500"
            style={{ width: `${Math.max(0, Math.min(100, score ?? 0))}%` }}
          />
        </div>
        <span className="font-mono text-sm text-slate-100">{score ?? '—'}</span>
      </div>
      <div className="flex flex-wrap gap-1.5 text-[11px]">
        <span className="rounded bg-red-500/15 px-1.5 py-0.5 text-red-400">
          涨停 {limit?.limit_up ?? 0}
        </span>
        <span className="rounded bg-emerald-500/15 px-1.5 py-0.5 text-emerald-400">
          跌停 {limit?.limit_down ?? 0}
        </span>
        <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          炸板 {limit?.broken ?? 0}
        </span>
        <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          封板率 {limit?.seal_rate == null ? '—' : `${limit.seal_rate.toFixed(0)}%`}
        </span>
        <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          成交 {fmtAmountYi(data.amount?.total)}
        </span>
      </div>
    </SectionCard>
  )
}

function BreadthCard({ data }: { data: MarketOverview }) {
  const b = data.breadth
  const total = b?.total ?? 0
  const upPct = total > 0 ? ((b.up ?? 0) / total) * 100 : 0
  const downPct = total > 0 ? ((b.down ?? 0) / total) * 100 : 0
  return (
    <SectionCard title={`广度 · ${total} 家`}>
      {total === 0 ? (
        <p className="py-2 text-xs text-slate-500">暂无分区数据（等待盘后同步）</p>
      ) : (
        <>
          <div className="mb-1.5 flex items-baseline justify-between text-xs">
            <span className="text-red-400">
              <ArrowUpRight className="mr-0.5 inline h-3.5 w-3.5" />
              {b.up} 上涨
            </span>
            <span className="text-slate-400">平 {b.flat}</span>
            <span className="text-emerald-400">
              {b.down} 下跌
              <ArrowDownRight className="ml-0.5 inline h-3.5 w-3.5" />
            </span>
          </div>
          <div className="flex h-2 overflow-hidden rounded-full bg-slate-800">
            <div className="bg-red-400" style={{ width: `${upPct}%` }} />
            <div className="bg-emerald-400" style={{ width: `${downPct}%` }} />
          </div>
          <div className="mt-1.5 flex justify-between font-mono text-[11px] text-slate-500">
            <span>均值 {fmtPct(b.avg_pct)}</span>
            <span>中位 {fmtPct(b.median_pct)}</span>
          </div>
        </>
      )}
    </SectionCard>
  )
}

function DistributionCard({ data }: { data: MarketOverview }) {
  const bands = data.distribution ?? []
  const max = Math.max(1, ...bands.map(b => b.count))
  return (
    <SectionCard title="涨跌分布">
      <div className="space-y-1">
        {bands.map(band => (
          <div key={band.label} className="flex items-center gap-2 text-[11px]">
            <span className="w-12 shrink-0 text-right font-mono text-slate-400">{band.label}</span>
            <div className="h-2.5 flex-1 overflow-hidden rounded-sm bg-slate-800/60">
              <div
                className={`h-full rounded-sm ${band.label.startsWith('-') || band.label.includes('跌') ? 'bg-emerald-400/80' : 'bg-red-400/80'}`}
                style={{ width: `${(band.count / max) * 100}%` }}
              />
            </div>
            <span className="w-14 shrink-0 font-mono text-slate-300">{band.count}</span>
          </div>
        ))}
      </div>
    </SectionCard>
  )
}

function LadderPreview({ data }: { data: MarketOverview }) {
  const tiers = (data.limit?.tiers ?? []).filter(t => t.count > 0)
  return (
    <SectionCard title="连板梯队">
      {tiers.length === 0 ? (
        <p className="py-2 text-xs text-slate-500">当前无连板（或分区数据未同步）</p>
      ) : (
        <>
          <div className="mb-2 flex flex-wrap gap-1.5">
            {[...tiers]
              .sort((a, b) => b.boards - a.boards)
              .map(t => (
                <span
                  key={t.boards}
                  className="rounded bg-red-500/15 px-1.5 py-0.5 text-[11px] text-red-400"
                >
                  {t.boards}板 {t.count}只
                </span>
              ))}
          </div>
          <div className="space-y-0.5">
            {[...tiers]
              .sort((a, b) => b.boards - a.boards)
              .flatMap(t => t.stocks.slice(0, 2).map(s => ({ ...s, boards: t.boards })))
              .slice(0, 5)
              .map(s => (
                <div key={s.symbol} className="flex items-center gap-2 text-xs">
                  <span className="rounded bg-slate-800 px-1 py-px text-[10px] text-red-400">
                    {s.boards}板
                  </span>
                  <span className="truncate text-slate-200">{s.name ?? s.symbol}</span>
                  <span className="ml-auto shrink-0 font-mono text-[11px] text-slate-500">
                    {fmtAmountYi(s.amount)}
                  </span>
                </div>
              ))}
          </div>
        </>
      )}
      <Link
        to="/limit-ladder"
        className="mt-2 block text-center text-[11px] text-sky-400 underline-offset-2"
      >
        完整梯队 →
      </Link>
    </SectionCard>
  )
}

type RankKey = 'top_gainers' | 'top_losers' | 'turnover_leaders' | 'active_leaders'

const RANK_TABS: { key: RankKey; label: string }[] = [
  { key: 'top_gainers', label: '涨幅榜' },
  { key: 'top_losers', label: '跌幅榜' },
  { key: 'turnover_leaders', label: '成交额' },
  { key: 'active_leaders', label: '活跃' },
]

function RankSection({ data }: { data: MarketOverview }) {
  const [tab, setTab] = useState<RankKey>('top_gainers')
  const rows: TopStock[] = data[tab] ?? []
  return (
    <SectionCard title="TOP 榜单">
      <div className="mb-2 flex gap-1">
        {RANK_TABS.map(t => (
          <button
            key={t.key}
            onClick={() => setTab(t.key)}
            className={`rounded-md px-2 py-1 text-[11px] transition-colors ${
              tab === t.key
                ? 'bg-sky-500/20 text-sky-300'
                : 'bg-slate-800/60 text-slate-400'
            }`}
          >
            {t.label}
          </button>
        ))}
      </div>
      {rows.length === 0 ? (
        <p className="py-2 text-xs text-slate-500">该榜暂无数据</p>
      ) : (
        <div className="space-y-1">
          {rows.slice(0, 5).map(s => (
            <div key={s.symbol} className="flex items-center gap-2 text-xs">
              <span className="w-12 shrink-0 truncate text-slate-200">{s.name ?? s.symbol}</span>
              <span className="rounded bg-slate-800 px-1 py-px text-[10px] text-slate-400">
                {s.board}
              </span>
              <span className="ml-auto shrink-0 font-mono text-slate-300">
                {fmtPrice(s.close)}
              </span>
              <span className={`w-14 shrink-0 text-right font-mono ${pctTone(s.change_pct)}`}>
                {fmtPct(s.change_pct)}
              </span>
            </div>
          ))}
        </div>
      )}
    </SectionCard>
  )
}

const TILES = [
  { to: '/concept-analysis', label: '概念·行业', icon: Tags },
  { to: '/heatmap', label: '热力图', icon: Flame },
  { to: '/events', label: '事件日历', icon: CalendarClock },
  { to: '/limit-ladder', label: '连板梯队', icon: ArrowUpRight },
]

function EntryTiles() {
  return (
    <div className="grid grid-cols-4 gap-2">
      {TILES.map(t => (
        <Link
          key={t.to}
          to={t.to}
          className="flex flex-col items-center gap-1 rounded-xl border border-slate-800 bg-slate-900/60 py-2.5 text-[11px] text-slate-300"
        >
          <t.icon className="h-5 w-5 text-sky-400" strokeWidth={1.8} />
          {t.label}
        </Link>
      ))}
    </div>
  )
}

export default function MarketPage() {
  const overviewQ = useQuery({
    queryKey: ['market', 'overview'],
    queryFn: marketApi.overview,
    refetchInterval: 60_000,
  })
  const data = overviewQ.data

  if (overviewQ.isPending) {
    return (
      <div className="flex justify-center py-16">
        <SpinLoading color="default" />
      </div>
    )
  }
  if (overviewQ.isError || !data) {
    return (
      <div className="space-y-2 rounded-xl border border-amber-500/30 bg-amber-500/10 p-4 text-sm text-amber-300">
        <div className="flex items-center gap-1.5">
          <TriangleAlert className="h-4 w-4" />
          加载失败：{errText(overviewQ.error)}
        </div>
        <button
          onClick={() => overviewQ.refetch()}
          className="flex items-center gap-1 text-xs text-sky-400"
        >
          <RefreshCw className="h-3.5 w-3.5" /> 重试
        </button>
      </div>
    )
  }

  return (
    <div className="space-y-3">
      <div className="flex items-center justify-between text-[11px] text-slate-500">
        <span>交易日期 {data.as_of}</span>
        <button
          onClick={() => overviewQ.refetch()}
          className="flex items-center gap-1 text-slate-400"
        >
          <RefreshCw className={`h-3.5 w-3.5 ${overviewQ.isFetching ? 'animate-spin' : ''}`} />
          刷新
        </button>
      </div>
      <IndexCards data={data} />
      <EmotionStrip data={data} />
      <BreadthCard data={data} />
      <DistributionCard data={data} />
      <LadderPreview data={data} />
      <RankSection data={data} />
      <EntryTiles />
    </div>
  )
}
