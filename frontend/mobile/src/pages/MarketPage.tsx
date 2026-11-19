import { useMemo, useState } from 'react'
import { Link } from 'react-router-dom'
import { useQuery } from '@tanstack/react-query'
import {
  ArrowDownRight,
  ArrowUpRight,
  BarChart3,
  BookOpen,
  CalendarClock,
  ChevronRight,
  Flame,
  RefreshCw,
  Tags,
  TriangleAlert,
  Wallet,
} from 'lucide-react'
import { SpinLoading } from 'antd-mobile'
import { ApiError } from '../api/client'
import BriefingCard from '../components/BriefingCard'
import { marketApi, type MarketOverview, type TopStock } from '../api/market'
import { regimeApi } from '../api/regime'
import type { MarketPhase } from '../api/regime'
import { ladderApi } from '../api/ladder'
import { extDataApi } from '../api/extdata'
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
        <PromotionBadge />
        <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
          成交 {fmtAmountYi(data.amount?.total)}
        </span>
      </div>
    </SectionCard>
  )
}

// M17-P6 首板晋级率徽章（开盘啦情绪周期形态）：promotion from=1（昨日首板 →
// 今日 2 板比例）。纯 enriched 本地口径；样本 0/分区缺 → 不渲染（不冒充 0%）。
// 与题材热榜卡共用 ['ladder','hot'] query——react-query 同 key 单请求。
function PromotionBadge() {
  const ladderQ = useQuery({
    queryKey: ['ladder', 'hot'],
    queryFn: () => ladderApi.ladder(),
    staleTime: 60_000,
  })
  const p1 = ladderQ.data?.promotion?.find(r => r.from === 1)
  if (p1?.rate == null) return null
  return (
    <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-amber-400">
      首板晋级 {(p1.rate * 100).toFixed(0)}%
    </span>
  )
}

// ---- M17-P4 题材热榜卡（开盘啦首页形态）----
// ext_gn_ths 概念映射 × 今日涨停名单（status=limit_up）→ 概念涨停计数 Top3。
// 客户端聚合（复用 ConceptPage 轻量投影模式）；双数据面任一缺 → 空态如实（ADR-0003）。
// 「N个涨停」是当日事实计数，非推荐信号（不荐股红线）。

/**
 * 属性标签排除名单（[M21-P3]）：ext_gn_ths「所属概念」列混有非题材的属性/
 * 指数成分标签（融资融券、沪深港通持股等）——它们成员基数大，涨停数天然高，
 * 混进热度榜会顶掉真题材（GUI 走查实证：热榜 Top3 曾被 融资融券/深股通 占据）。
 * 硬编码于聚合处（数据面无类型标注可用，名单随数据面观察扩充）。
 */
const CONCEPT_EXCLUDE = new Set([
  '融资融券', '深股通', '沪股通', '转融券标的', '沪深300样本股', '上证50样本股',
  '上证180样本股', '中证500样本股', 'MSCI中国', '富时罗素', '标普道琼斯',
  '创业板综', 'ST板块', '昨日涨停', '昨日连板', '昨日触板', '百元股', '低价股',
  '高送转', '预盈预增', '预亏预减', '机构重仓', '基金重仓', '社保重仓', 'QFII重仓',
  '券商重仓', '信托重仓', '保险重仓', '养老金持股', 'hs300_', 'sz50', 'zz500',
])

/** 概念标签拆分：与 ConceptPage 同一分隔符集合（后端 dimension-members 同口径）。 */
function splitConcepts(raw: string | null | undefined): string[] {
  return raw ? raw.split(/[、，,；;|/\s-]+/).map(s => s.trim()).filter(Boolean) : []
}

function ThemeHotCard() {
  const ladderQ = useQuery({
    queryKey: ['ladder', 'hot'],
    queryFn: () => ladderApi.ladder(),
    staleTime: 60_000,
  })
  const configsQ = useQuery({
    queryKey: ['extdata', 'configs'],
    queryFn: extDataApi.configs,
    staleTime: 600_000,
  })
  const config = configsQ.data?.items.find(c => c.id === 'ext_gn_ths')
  const field = config?.fields.find(
    f => f.name.includes('所属') || f.label.includes('所属'),
  )?.name
  const rowsQ = useQuery({
    queryKey: ['extdata', 'rows', 'ext_gn_ths', 'symbol', field],
    queryFn: () => extDataApi.rows('ext_gn_ths', { columns: `symbol,${field}` }),
    enabled: field != null,
    staleTime: 5 * 60_000,
  })

  const hot = useMemo(() => {
    const limitUps = new Set<string>()
    for (const t of ladderQ.data?.tiers ?? []) {
      for (const s of t.stocks) {
        if (s.status === 'limit_up') limitUps.add(s.symbol)
      }
    }
    if (limitUps.size === 0 || field == null || !rowsQ.data) return []
    const counts = new Map<string, number>()
    for (const row of rowsQ.data.rows) {
      const sym = row['symbol']
      if (sym == null || !limitUps.has(sym)) continue
      for (const label of splitConcepts(row[field])) {
        if (CONCEPT_EXCLUDE.has(label)) continue   // [M21-P3] 属性标签不计题材热度
        counts.set(label, (counts.get(label) ?? 0) + 1)
      }
    }
    return [...counts.entries()].sort((a, b) => b[1] - a[1]).slice(0, 3)
  }, [ladderQ.data, rowsQ.data, field])

  return (
    <SectionCard title="题材热榜">
      {hot.length === 0 ? (
        <p className="py-2 text-xs text-slate-500">
          暂无题材涨停统计（需概念映射数据与当日涨停名单齐备）
        </p>
      ) : (
        <div className="space-y-1.5">
          {hot.map(([label, n], i) => (
            <Link
              key={label}
              to={`/concept-analysis?keyword=${encodeURIComponent(label)}`}
              className="flex items-center gap-2 text-xs"
            >
              <span className="rounded bg-red-500/80 px-1 py-px text-[10px] font-medium text-white">
                热
              </span>
              <span className="truncate text-slate-200">{label}</span>
              <span className="ml-auto shrink-0 rounded border border-red-500/40 px-1.5 py-px text-[10px] text-red-400">
                {n}个涨停
              </span>
              {i === 0 && <Flame className="h-3 w-3 shrink-0 text-red-400" />}
            </Link>
          ))}
        </div>
      )}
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

// M17-P4 通用磁贴扩至 8 个（开盘啦宫格形态）：龙虎榜/复盘/ETF/同步直达。
// 复盘数据与 post 时段主磁贴重复是有意保留（不同时段入口密度不同）。
const TILES = [
  { to: '/concept-analysis', label: '题材库', icon: Tags },
  { to: '/heatmap', label: '热力图', icon: Flame },
  { to: '/events', label: '事件日历', icon: CalendarClock },
  { to: '/limit-ladder', label: '连板梯队', icon: ArrowUpRight },
  { to: '/recap?tab=dragon', label: '龙虎榜', icon: BarChart3 },
  { to: '/recap', label: '复盘数据', icon: BookOpen },
  { to: '/etf', label: 'ETF 基金', icon: Wallet },
  { to: '/sync', label: '数据同步', icon: RefreshCw },
]

// M11-P2 时段驾驶舱：按本地时钟切交易时段，磁贴重排到当前时段最常用的面。
// 本地钟近似（非交易日历，周末/节假日按盘后语义处理），页尾如实标注。
type Session = 'pre' | 'intraday' | 'post'

function currentSession(now = new Date()): Session {
  const day = now.getDay()
  if (day === 0 || day === 6) return 'post' // 周末按盘后（复盘/同步语义）
  const minutes = now.getHours() * 60 + now.getMinutes()
  if (minutes < 9 * 60 + 30) return 'pre'
  if (minutes <= 15 * 60) return 'intraday'
  return 'post'
}

const SESSION_TILES: Record<Session, { to: string; label: string; icon: typeof Tags }[]> = {
  pre: [
    { to: '/recap', label: '复盘数据', icon: CalendarClock },
    { to: '/abnormal', label: '异动雷达', icon: Flame },
    { to: '/limit-ladder', label: '连板梯队', icon: ArrowUpRight },
    { to: '/sync', label: '数据同步', icon: RefreshCw },
  ],
  intraday: [
    { to: '/abnormal', label: '异动雷达', icon: Flame },
    { to: '/heatmap', label: '热力图', icon: Tags },
    { to: '/limit-ladder', label: '连板梯队', icon: ArrowUpRight },
    { to: '/concept-analysis', label: '概念·行业', icon: Tags },
  ],
  post: [
    { to: '/sync', label: '数据同步', icon: RefreshCw },
    { to: '/recap', label: '复盘数据', icon: CalendarClock },
    { to: '/abnormal', label: '异动雷达', icon: Flame },
    { to: '/regime', label: '市场环境', icon: Flame },
  ],
}

const SESSION_LABEL: Record<Session, string> = {
  pre: '盘前', intraday: '盘中', post: '盘后',
}

function EntryTiles() {
  const session = currentSession()
  const tiles = SESSION_TILES[session]
  return (
    <div>
      <div className="mb-1.5 flex items-center justify-between px-1">
        <span className="text-[10px] tracking-wider text-slate-600">
          {SESSION_LABEL[session]} · 按时段常用
        </span>
        <span className="text-[10px] text-slate-600">按本地时钟近似</span>
      </div>
      <div className="grid grid-cols-4 gap-2">
        {tiles.map(t => (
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
      <div className="mt-2 grid grid-cols-4 gap-2">
        {TILES.map(t => (
          <Link
            key={t.to}
            to={t.to}
            className="flex flex-col items-center gap-1 rounded-xl border border-slate-800/60 bg-slate-900/40 py-2 text-[10px] text-slate-500"
          >
            <t.icon className="h-4 w-4 text-slate-500" strokeWidth={1.8} />
            {t.label}
          </Link>
        ))}
      </div>
    </div>
  )
}

// M11-P2 阶段横幅：首页常驻「市场处于情绪周期什么位置 + 该以什么姿态应对」
// 一行（上游 MARKET_PHASE_GUIDE 应对文案同源）。数据取 /regime/latest
// （10min stale）；无数据/加载失败静默不渲染——横幅是装饰性加速器，不打扰
// 原有首页。点击进 /regime 详情。
const BANNER_PHASE: Record<MarketPhase, { label: string; action: string; dot: string; text: string; bg: string; border: string }> = {
  ice: { label: '冰点', action: '观望 · 跟踪率先异动股', dot: '#38bdf8', text: 'text-sky-300', bg: 'bg-sky-500/10', border: 'border-sky-500/30' },
  ignite: { label: '启动', action: '试仓主线 · 快进快出', dot: '#f59e0b', text: 'text-amber-300', bg: 'bg-amber-500/10', border: 'border-amber-500/30' },
  rally: { label: '主升', action: '持股 · 顺势而为', dot: '#ef4444', text: 'text-red-300', bg: 'bg-red-500/10', border: 'border-red-500/30' },
  climax: { label: '高潮', action: '逐步兑现 · 不追高', dot: '#d946ef', text: 'text-fuchsia-300', bg: 'bg-fuchsia-500/10', border: 'border-fuchsia-500/30' },
  ebb: { label: '退潮', action: '防守 · 不接力', dot: '#14b8a6', text: 'text-teal-300', bg: 'bg-teal-500/10', border: 'border-teal-500/30' },
  repair: { label: '修复', action: '轻仓试错 · 控回撤', dot: '#94a3b8', text: 'text-slate-300', bg: 'bg-slate-500/10', border: 'border-slate-500/30' },
}

function PhaseBanner() {
  const latestQ = useQuery({
    queryKey: ['regime-latest'],
    queryFn: regimeApi.latest,
    staleTime: 600_000,
    retry: false,
  })
  const row = latestQ.data?.row
  if (!row) return null
  const p = BANNER_PHASE[row.phase] ?? BANNER_PHASE.repair
  return (
    <Link
      to="/regime"
      className={`flex items-center justify-between rounded-xl border px-3 py-2 ${p.border} ${p.bg}`}
    >
      <div className="flex min-w-0 items-center gap-2">
        <span className="h-2 w-2 shrink-0 rounded-full" style={{ background: p.dot }} />
        <span className={`shrink-0 text-[13px] font-semibold ${p.text}`}>{p.label}</span>
        <span className="truncate text-[11px] text-slate-400">{p.action}</span>
      </div>
      <ChevronRight className="h-3.5 w-3.5 shrink-0 text-slate-500" />
    </Link>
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
      <PhaseBanner />
      <BriefingCard data={data} />
      <EmotionStrip data={data} />
      <ThemeHotCard />
      <BreadthCard data={data} />
      <DistributionCard data={data} />
      <LadderPreview data={data} />
      <RankSection data={data} />
      <EntryTiles />
    </div>
  )
}
