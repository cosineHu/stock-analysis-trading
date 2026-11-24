import { useMemo, useState, useEffect, useRef } from 'react'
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
// M67 市场体检：六维情绪雷达 + 半圆温度仪表（几何镜像桌面 vendor EmotionRadar，
// 设计参考投资科学的「市场温度」六维呈现）；纯函数在 lib/marketRadar.ts（node:test 锁）
import { gaugeArc, radarGeometry, scoreTone } from '../lib/marketRadar'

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

// M71 大盘分时卡：指数 chips（复用 overview.indices 清单）→ /api/index/minute
// （东财 klt=1 最新会话 live；fail-closed 空态如实）。收价折线 + 昨收虚线
//（pre_close 缺不画——键缺不造）；option 构建纯函数 lib/indexMinute.ts（锁）。
function IndexMinuteCard({ data }: { data: MarketOverview }) {
  const symbols = data.indices.map(i => i.symbol)
  const [sym, setSym] = useState<string | null>(null)
  const active = sym ?? symbols[0] ?? null
  const minuteQ = useQuery({
    queryKey: ['index-minute', active],
    queryFn: () => marketApi.indexMinute(active as string),
    enabled: active != null,
    staleTime: 60_000,
  })
  const ref = useRef<HTMLDivElement>(null)
  const chartRef = useRef<ECharts | null>(null)
  useEffect(() => {
    if (!ref.current) return
    const chart = init(ref.current)
    chartRef.current = chart
    return () => {
      chart.dispose()
      chartRef.current = null
    }
  }, [])
  const rows = minuteQ.data?.rows ?? []
  const preClose = minuteQ.data?.pre_close ?? null
  useEffect(() => {
    const chart = chartRef.current
    if (!chart) return
    const opt = buildIndexMinuteOption(rows, preClose)
    if (opt == null) {
      chart.clear()
      return
    }
    chart.setOption(opt as EChartsCoreOption, true)
    // 高度从 0（无数据）过渡到 180（有数据）后需 resize 才能铺满
    chart.resize()
  }, [rows, preClose])

  return (
    <SectionCard
      title={`大盘分时${minuteQ.data?.date ? ` · ${minuteQ.data.date}` : ''}`}
    >
      <div className="mb-2 flex gap-1 overflow-x-auto">
        {data.indices.map(i => (
          <button
            key={i.symbol}
            onClick={() => setSym(i.symbol)}
            className={`shrink-0 rounded-md px-2 py-1 text-[11px] transition-colors ${
              active === i.symbol
                ? 'bg-sky-500/20 text-sky-300'
                : 'bg-slate-800/60 text-slate-400'
            }`}
          >
            {i.name}
          </button>
        ))}
      </div>
      {minuteQ.isPending && rows.length === 0 && (
        <p className="py-3 text-center text-[11px] text-slate-600">加载分时…</p>
      )}
      {minuteQ.isError && (
        <p className="text-[11px] text-rose-400/80">{minuteQ.error?.message ?? '加载失败'}</p>
      )}
      {/* 容器恒挂载（init effect 依赖 [] 只跑一次——条件渲染会让 ref 永不初始化，
          M71 走查实证的空 canvas bug）；无数据高度收 0，空态文案如实 */}
      <div ref={ref} style={{ height: rows.length > 0 ? 180 : 0 }} />
      {rows.length === 0 && !minuteQ.isPending && !minuteQ.isError && (
        <p className="py-3 text-center text-[11px] text-slate-500">
          分时数据不可用（数据源未就绪或非交易会话）
        </p>
      )}
    </SectionCard>
  )
}

function EmotionStrip({ data }: { data: MarketOverview }) {
  const score = data.emotion?.score ?? null
  const tone = scoreTone(score)
  const limit = data.limit
  return (
    <SectionCard title={`市场情绪 · ${data.emotion?.label ?? '—'}`}>
      {/* M67：线性条升级为半圆温度仪表（投资科学「市场温度」形态）——0-100
          左→顶→右，色随分档（scoreTone 红强绿弱）。score 缺料画空轨道如实。 */}
      <div className="flex items-center gap-3">
        <svg
          viewBox="0 0 120 70"
          className="h-[70px] w-[120px] shrink-0"
          role="img"
          aria-label={`市场情绪 ${score ?? '—'} 分`}
        >
          <path d={gaugeArc(score, 46, 60, 64, true)} fill="none" stroke="#1e293b" strokeWidth="8" strokeLinecap="round" />
          {score != null && Number.isFinite(score) && score > 0 && (
            <path d={gaugeArc(score, 46, 60, 64)} fill="none" stroke={tone} strokeWidth="8" strokeLinecap="round" />
          )}
          <text x="60" y="60" textAnchor="middle" style={{ fill: tone, fontSize: 20, fontWeight: 700 }} className="font-mono">
            {score ?? '—'}
          </text>
          <text x="10" y="68" textAnchor="middle" className="fill-slate-600" style={{ fontSize: 8 }}>0</text>
          <text x="60" y="12" textAnchor="middle" className="fill-slate-600" style={{ fontSize: 8 }}>50</text>
          <text x="110" y="68" textAnchor="middle" className="fill-slate-600" style={{ fontSize: 8 }}>100</text>
        </svg>
        <div className="grid flex-1 grid-cols-2 gap-1.5">
          <span className="rounded bg-red-500/15 px-1.5 py-0.5 text-center text-[11px] text-red-400">
            涨停 {limit?.limit_up ?? 0}
          </span>
          <span className="rounded bg-emerald-500/15 px-1.5 py-0.5 text-center text-[11px] text-emerald-400">
            跌停 {limit?.limit_down ?? 0}
          </span>
          <span className="rounded bg-slate-800 px-1.5 py-0.5 text-center text-[11px] text-slate-400">
            炸板 {limit?.broken ?? 0}
          </span>
          {/* M129：封板率此前恒 100%（后端 broken 恒 0）——现在是真值；
              涨停+炸板都为 0 时后端给 0（无样本），此处显示 — 而不是 0% */}
          <span className="rounded bg-slate-800 px-1.5 py-0.5 text-center text-[11px] text-slate-400">
            封板率{' '}
            {limit?.seal_rate == null || (limit?.limit_up ?? 0) + (limit?.broken ?? 0) === 0
              ? '—'
              : `${limit.seal_rate.toFixed(0)}%`}
          </span>
          <span className="col-span-2 rounded bg-slate-800 px-1.5 py-0.5 text-center text-[11px] text-slate-400">
            成交 {fmtAmountYi(data.amount?.total)}
          </span>
          <span className="col-span-2 -mt-0.5 text-center">
            <PromotionBadge />
          </span>
        </div>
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

// [M21-P3] 属性标签排除与聚合已抽至 lib/conceptHeat.ts（M22 题材库段共用）
import { aggregateLimitHeat, limitUpSetOf } from '../lib/conceptHeat'
// M69 板块领涨领跌榜（投资科学「行业/概念涨跌榜」形态）：/api/heatmap/sectors
// 按涨跌幅排序 TopN——涨跌榜是当日事实排序，非推荐信号（不荐股红线）
import { heatmapApi } from '../api/heatmap'
// M134 量能卡纯逻辑（百分比/缺列两处陷阱在 lib 层单测锁定）
import { volumeCells } from '../lib/marketVolume'
import type { HeatmapTag } from '../api/heatmap'
import { topSectors } from '../lib/sectorRank'
// M71 大盘分时卡（投资科学 daily-watch「上证指数分时」形态）：指数 chips +
// 收价折线 + 昨收虚线；数据面 /api/index/minute（东财 klt=1 live，fail-closed）
import { init, use as registerECharts } from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, MarkLineComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { ECharts, EChartsCoreOption } from 'echarts/core'
import { buildIndexMinuteOption } from '../lib/indexMinute'

registerECharts([LineChart, GridComponent, MarkLineComponent, TooltipComponent, CanvasRenderer])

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
    const todaySet = limitUpSetOf(ladderQ.data?.tiers ?? [])
    if (todaySet.size === 0 || field == null || !rowsQ.data) return []
    return aggregateLimitHeat(rowsQ.data.rows, row => row[field] ?? null, todaySet, null)
  }, [ladderQ.data, rowsQ.data, field])

  return (
    <SectionCard title="题材热榜">
      {hot.length === 0 ? (
        <p className="py-2 text-xs text-slate-500">
          暂无题材涨停统计（需概念映射数据与当日涨停名单齐备）
        </p>
      ) : (
        <div className="space-y-1.5">
          {hot.slice(0, 3).map((x, i) => (
            <Link
              key={x.label}
              to={`/concept-analysis?keyword=${encodeURIComponent(x.label)}`}
              className="flex items-center gap-2 text-xs"
            >
              <span className="rounded bg-red-500/80 px-1 py-px text-[10px] font-medium text-white">
                热
              </span>
              <span className="truncate text-slate-200">{x.label}</span>
              <span className="ml-auto shrink-0 rounded border border-red-500/40 px-1.5 py-px text-[10px] text-red-400">
                {x.count}个涨停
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
          <div className="mt-1.5 flex items-center justify-between font-mono text-[11px] text-slate-500">
            <span>均值 {fmtPct(b.avg_pct)}</span>
            <span>中位 {fmtPct(b.median_pct)}</span>
          </div>
          {/* M67：强势/弱势 chips（vendor KpiWidget 口径：涨跌 ≥3% 计数）——
              breadth 里躺着的键移动端此前零消费 */}
          <div className="mt-1.5 flex gap-1.5 text-[11px]">
            <span className="rounded bg-red-500/15 px-1.5 py-0.5 text-red-400">
              强势 {b.strong_up}
            </span>
            <span className="rounded bg-emerald-500/15 px-1.5 py-0.5 text-emerald-400">
              弱势 {b.strong_down}
            </span>
            <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-500">涨跌 ≥3%</span>
          </div>
        </>
      )}
    </SectionCard>
  )
}

// ---- M67 市场体检三卡（后端 overview/market 已返回、移动端此前零消费的键）----
// radar（六维情绪）/ trend（均线站上统计）/ boards（交易板块涨跌）——全部
// 如实渲染，缺料空态；radar 几何镜像桌面 vendor EmotionRadar（起点 -90°、
// 三档网格、中心分数），trend 高低比口径与 vendor TrendWidget 一致。

function RadarCard({ data }: { data: MarketOverview }) {
  const dims = data.radar ?? []
  const score = data.emotion?.score ?? null
  const geo = useMemo(() => radarGeometry(dims), [dims])
  const tone = scoreTone(score)
  return (
    <SectionCard title="情绪雷达 · 六维">
      {!geo ? (
        <p className="py-2 text-xs text-slate-500">暂无雷达数据</p>
      ) : (
        <svg viewBox="0 0 240 240" className="mx-auto h-56" role="img" aria-label="情绪雷达六维">
          <defs>
            <radialGradient id="m67RadarFill" cx="50%" cy="45%" r="70%">
              <stop offset="0%" stopColor={`${tone}57`} />
              <stop offset="100%" stopColor={`${tone}1f`} />
            </radialGradient>
            <radialGradient id="m67RadarCenter" cx="50%" cy="50%" r="55%">
              <stop offset="0%" stopColor="#0f172a" stopOpacity="0.95" />
              <stop offset="68%" stopColor="#0f172a" stopOpacity="0.7" />
              <stop offset="100%" stopColor="#0f172a" stopOpacity="0" />
            </radialGradient>
          </defs>
          {geo.gridPolygons.map((pts, i) => (
            <polygon
              key={i}
              points={pts}
              fill={i % 2 === 0 ? 'rgba(30,41,59,0.55)' : 'rgba(30,41,59,0.3)'}
              stroke={i === 0 ? 'rgba(51,65,85,0.9)' : 'rgba(51,65,85,0.5)'}
              strokeWidth={i === 0 ? 1.2 : 0.8}
            />
          ))}
          {geo.points.map(p => (
            <line key={`spoke-${p.key}`} x1="120" y1="120" x2={p.gx} y2={p.gy} stroke="rgba(51,65,85,0.4)" />
          ))}
          <polygon points={geo.polygon} fill="url(#m67RadarFill)" stroke={tone} strokeWidth="2" />
          {geo.points.map(p => (
            <circle key={`dot-${p.key}`} cx={p.x} cy={p.y} r="2.8" fill={tone} stroke="#0f172a" strokeWidth="1" />
          ))}
          <circle cx="120" cy="120" r="29" fill="url(#m67RadarCenter)" />
          <text x="120" y="127" textAnchor="middle" className="fill-slate-100 font-mono text-[24px] font-bold">
            {score ?? '—'}
          </text>
          {geo.points.map(p => (
            <text
              key={`lb-${p.key}`}
              x={p.lx}
              y={p.ly + 4}
              textAnchor="middle"
              className="fill-slate-400 text-[10px] font-medium"
            >
              {p.label}
            </text>
          ))}
        </svg>
      )}
    </SectionCard>
  )
}

function TrendCard({ data }: { data: MarketOverview }) {
  const t = data.trend ?? {}
  const num = (k: string): number | null => {
    const v = t[k]
    return typeof v === 'number' && Number.isFinite(v) ? v : null
  }
  const ma5 = num('above_ma5_pct')
  const ma20 = num('above_ma20_pct')
  const ma60 = num('above_ma60_pct')
  const nh = num('new_high')
  const nl = num('new_low')
  // 高低比 vendor TrendWidget 口径：新高÷(新高+新低)；双零 → 50（中性口径，
  // 桌面同款——非数据伪造，双零时无强弱可判）
  const hl =
    nh != null && nl != null ? (nh + nl > 0 ? Math.round((nh / (nh + nl)) * 100) : 50) : null
  const cells = [
    { label: '站上MA5', value: ma5 == null ? '—' : `${ma5.toFixed(0)}%`, tone: 'text-sky-300' },
    { label: '站上MA20', value: ma20 == null ? '—' : `${ma20.toFixed(0)}%`, tone: 'text-sky-300' },
    { label: '站上MA60', value: ma60 == null ? '—' : `${ma60.toFixed(0)}%`, tone: 'text-sky-300' },
    { label: '60日新高', value: nh == null ? '—' : String(nh), tone: 'text-red-400' },
    { label: '60日新低', value: nl == null ? '—' : String(nl), tone: 'text-emerald-400' },
    {
      label: '高低比',
      value: hl == null ? '—' : `${hl}%`,
      tone: nh != null && nl != null && nh >= nl ? 'text-red-400' : 'text-emerald-400',
    },
  ]
  return (
    <SectionCard title="趋势强度 · 均线与新高低">
      <div className="grid grid-cols-3 gap-1.5">
        {cells.map(c => (
          <div key={c.label} className="rounded-lg border border-slate-800/60 bg-slate-900/40 px-2 py-1.5">
            <div className="text-[10px] text-slate-500">{c.label}</div>
            <div className={`font-mono text-sm ${c.tone}`}>{c.value}</div>
          </div>
        ))}
      </div>
      <p className="mt-1.5 px-1 text-[10px] text-slate-600">
        高低比 = 新高 ÷（新高+新低）；双零 50% 中性口径（桌面同款）
      </p>
    </SectionCard>
  )
}

// M134 量能卡（投资科学「量能」形态）：/api/overview/market 的 activity 族。
// M129 起 vol_ratio / high_vol_ratio 是真值（此前恒 1.0 / 0），但移动端一直没有
// 消费点——用户看不到。两个渲染陷阱在 lib/marketVolume.ts 收口并单测锁定：
// ① high_vol_ratio 是百分比不是家数；② 本部署 turnover_rate 列全空，
// avg_turnover/high_turnover 恒 0 必须显示 —（否则读成极端缩量）。
function VolumeCard({ data }: { data: MarketOverview }) {
  const cells = volumeCells(data.activity, data.breadth?.total ?? null)
  return (
    <SectionCard title="量能 · 量比与放量">
      <div className="grid grid-cols-2 gap-1.5">
        {cells.map(c => (
          <div
            key={c.label}
            className="rounded-lg border border-slate-800/60 bg-slate-900/40 px-2 py-1.5"
            title={c.hint}
          >
            <div className="text-[10px] text-slate-500">{c.label}</div>
            <div className={`font-mono text-sm ${c.tone ?? 'text-slate-300'}`}>{c.value}</div>
          </div>
        ))}
      </div>
      <p className="mt-1.5 px-1 text-[10px] text-slate-600">
        量比 = 今日量 ÷ 前 5 日均量；放量占比 = 量比 ≥ 1.5 的标的比例
      </p>
    </SectionCard>
  )
}

// M69 板块涨跌榜（投资科学 daily-watch 形态）：行业/概念两 tab × 领涨/领跌
// Top10。数据面 /api/heatmap/sectors（板块名+涨跌幅）；member_count/top_gainer
// 本部署缺源 → 榜内只呈现名字+涨跌幅（缺=键缺）。纯函数 lib/sectorRank.ts。
function SectorRankCard() {
  const [tag, setTag] = useState<HeatmapTag>('industry')
  const [dir, setDir] = useState<'up' | 'down'>('up')
  const q = useQuery({
    queryKey: ['heatmap', 'sectors', tag],
    queryFn: () => heatmapApi.sectors(tag),
    staleTime: 60_000,
  })
  const rows = useMemo(() => topSectors(q.data?.sectors ?? [], { direction: dir, topN: 10 }), [q.data, dir])
  return (
    <SectionCard title="板块涨跌榜">
      <div className="mb-2 flex gap-1">
        {(['industry', 'concept'] as HeatmapTag[]).map(t => (
          <button
            key={t}
            onClick={() => setTag(t)}
            className={`rounded-md px-2 py-1 text-[11px] transition-colors ${
              tag === t ? 'bg-sky-500/20 text-sky-300' : 'bg-slate-800/60 text-slate-400'
            }`}
          >
            {t === 'industry' ? '行业' : '概念'}
          </button>
        ))}
        <span className="mx-1 w-px bg-slate-800" />
        {(['up', 'down'] as const).map(d => (
          <button
            key={d}
            onClick={() => setDir(d)}
            className={`rounded-md px-2 py-1 text-[11px] transition-colors ${
              dir === d ? 'bg-slate-700 text-slate-100' : 'bg-slate-800/60 text-slate-400'
            }`}
          >
            {d === 'up' ? '领涨' : '领跌'}
          </button>
        ))}
      </div>
      {q.isPending && <p className="py-2 text-xs text-slate-500">加载板块…</p>}
      {q.isError && <p className="text-[11px] text-rose-400/80">{q.error?.message ?? '加载失败'}</p>}
      {!q.isPending && !q.isError && rows.length === 0 && (
        <p className="py-2 text-xs text-slate-500">暂无板块涨跌数据（等待盘后同步）</p>
      )}
      {rows.length > 0 && (
        <ol className="space-y-1">
          {rows.map((r, i) => (
            <li key={r.name} className="flex items-center gap-2 text-xs">
              <span className="w-4 shrink-0 text-right font-mono text-[10px] text-slate-600">{i + 1}</span>
              <Link
                to={`/concept-analysis?keyword=${encodeURIComponent(r.name)}`}
                className="min-w-0 truncate text-slate-200"
              >
                {r.name}
              </Link>
              <span
                className={`ml-auto shrink-0 font-mono ${
                  dir === 'up' ? 'text-red-400' : 'text-emerald-400'
                }`}
              >
                {r.changePct > 0 ? '+' : ''}
                {r.changePct.toFixed(2)}%
              </span>
            </li>
          ))}
        </ol>
      )}
      <Link to="/heatmap" className="mt-2 block text-center text-[11px] text-sky-400 underline-offset-2">
        板块热力图 →
      </Link>
    </SectionCard>
  )
}

// M72 板块资金流卡（投资科学「资金流入」列吸收件）：东财 clist f62 排行——
// 主力净流入降序 TopN，资金维度此前全仓缺失。东财板块体系（BK），与 THS
// 板块口径不同源——卡内如实标注。上游失败 available=false 空态如实。
function BoardFlowCard() {
  const [tag, setTag] = useState<'industry' | 'concept'>('industry')
  const flowQ = useQuery({
    queryKey: ['sector-flow', tag],
    queryFn: () => marketApi.sectorFlow(tag, 10),
    staleTime: 60_000,
  })
  const rows = flowQ.data?.rows ?? []
  return (
    <SectionCard title="板块资金流 · 主力净流入">
      <div className="mb-2 flex gap-1">
        {(['industry', 'concept'] as const).map(t => (
          <button
            key={t}
            onClick={() => setTag(t)}
            className={`rounded-md px-2 py-1 text-[11px] transition-colors ${
              tag === t ? 'bg-sky-500/20 text-sky-300' : 'bg-slate-800/60 text-slate-400'
            }`}
          >
            {t === 'industry' ? '行业' : '概念'}
          </button>
        ))}
        <span className="ml-auto self-center text-[10px] text-slate-600">东财口径</span>
      </div>
      {flowQ.isPending && <p className="py-2 text-xs text-slate-500">加载资金流…</p>}
      {flowQ.isError && (
        <p className="text-[11px] text-rose-400/80">{flowQ.error?.message ?? '加载失败'}</p>
      )}
      {!flowQ.isPending && !flowQ.isError && rows.length === 0 && (
        <p className="py-2 text-xs text-slate-500">资金流数据不可用（数据源未就绪）</p>
      )}
      {rows.length > 0 && (
        <ol className="space-y-1">
          {rows.map((r, i) => {
            const net = r.main_net
            const netYi = net != null ? net / 1e8 : null
            const inflow = net != null && net > 0
            return (
              <li key={r.code} className="flex items-center gap-2 text-xs">
                <span className="w-4 shrink-0 text-right font-mono text-[10px] text-slate-600">{i + 1}</span>
                <span className="min-w-0 flex-1 truncate text-slate-200">{r.name}</span>
                <span className={`shrink-0 font-mono text-[11px] ${pctTone(r.change_pct)}`}>
                  {r.change_pct != null ? `${r.change_pct > 0 ? '+' : ''}${r.change_pct.toFixed(2)}%` : '—'}
                </span>
                <span className={`w-20 shrink-0 text-right font-mono text-[11px] ${net == null ? 'text-slate-500' : inflow ? 'text-red-400' : 'text-emerald-400'}`}>
                  {netYi == null ? '—' : `${netYi > 0 ? '+' : ''}${netYi.toFixed(2)}亿`}
                </span>
                <span className="w-12 shrink-0 text-right font-mono text-[10px] text-slate-600">
                  {r.main_net_ratio != null ? `${r.main_net_ratio.toFixed(1)}%` : '—'}
                </span>
              </li>
            )
          })}
        </ol>
      )}
      {rows.length > 0 && (
        <p className="mt-1.5 px-1 text-[10px] text-slate-600">
          主力净流入（超大单+大单）· 右侧为占板块成交额比重 · 东财板块体系与热力图 THS 口径不同源
        </p>
      )}
    </SectionCard>
  )
}


/** M82 股指期货卡（wangwang-etf IF 板块吸收件）：IF 主力 + 沪深300 基差 +
 *  活跃度；贴水红/升水绿同涨跌色约定；stale 如实标注「缓存值」。 */
function IfBasisCard() {
  const q = useQuery({
    queryKey: ['futures-if-brief'],
    queryFn: marketApi.futuresIfBrief,
    staleTime: 30_000,
    refetchInterval: 60_000,
  })
  const d = q.data
  const basisState = d?.basis?.state
  const basisTone =
    basisState === '贴水' ? 'text-emerald-400' : basisState === '升水' ? 'text-red-400' : 'text-slate-400'
  return (
    <SectionCard title="股指期货 · IF 主力基差">
      {q.isPending && <p className="py-2 text-xs text-slate-500">加载期货面…</p>}
      {q.isError && <p className="text-[11px] text-rose-400/80">{q.error?.message ?? '加载失败'}</p>}
      {!q.isPending && !q.isError && d && !d.available && (
        <p className="py-2 text-xs text-slate-500">{d.note ?? '期货面暂不可用'}</p>
      )}
      {!q.isPending && !q.isError && d?.available && (
        <>
          <div className="mb-2 flex items-baseline gap-2">
            <span className="text-lg font-medium text-slate-100">{d.if?.price?.toFixed(1) ?? '—'}</span>
            <span className={`font-mono text-xs ${pctTone(d.if?.change_pct)}`}>
              {d.if?.change_pct != null
                ? `${d.if.change_pct > 0 ? '+' : ''}${d.if.change_pct.toFixed(2)}%`
                : '—'}
            </span>
            <span className="ml-auto text-[10px] text-slate-600">
              {d.stale ? '缓存值 · ' : ''}{d.quoted_at ?? ''}
            </span>
          </div>
          <div className="rounded-lg bg-slate-900/60 px-3 py-2">
            <div className="flex items-center justify-between">
              <span className="text-[11px] text-slate-400">期现基差（IF − 沪深300）</span>
              <span className={`text-xs font-medium ${basisTone}`}>
                {basisState ?? '—'}
              </span>
            </div>
            <div className="mt-1 flex items-baseline justify-between font-mono">
              <span className="text-base text-slate-100">
                {d.basis?.points != null
                  ? `${d.basis.points > 0 ? '+' : ''}${d.basis.points.toFixed(2)}`
                  : '—'}
              </span>
              <span className={`text-xs ${basisTone}`}>
                {d.basis?.pct != null
                  ? `${d.basis.pct > 0 ? '+' : ''}${d.basis.pct.toFixed(2)}%`
                  : '—'}
              </span>
            </div>
          </div>
          <div className="mt-2 grid grid-cols-2 gap-2 text-[11px]">
            <div className="rounded-lg bg-slate-900/60 px-2.5 py-1.5">
              <p className="text-[10px] text-slate-600">IF 当日</p>
              <p className="font-mono text-slate-200">
                量 {d.if?.volume != null ? d.if.volume.toLocaleString('zh-CN') : '—'} 手
              </p>
              <p className="font-mono text-slate-200">
                额 {d.if?.amount_yi != null ? `${d.if.amount_yi.toFixed(0)}亿` : '—'}
              </p>
            </div>
            <div className="rounded-lg bg-slate-900/60 px-2.5 py-1.5">
              <p className="text-[10px] text-slate-600">沪深300</p>
              <p className="font-mono text-slate-200">{d.csi300?.price?.toFixed(2) ?? '—'}</p>
              <p className={`font-mono ${pctTone(d.csi300?.change_pct)}`}>
                {d.csi300?.change_pct != null
                  ? `${d.csi300.change_pct > 0 ? '+' : ''}${d.csi300.change_pct.toFixed(2)}%`
                  : '—'}
              </p>
            </div>
          </div>
          {d.activity_window?.amount_sum_yi != null && (
            <p className="mt-2 text-[10px] text-slate-600">
              近 {d.activity_window.days ?? 5} 日合计：量{' '}
              {d.activity_window.volume_sum?.toLocaleString('zh-CN')} 手 · 额{' '}
              {d.activity_window.amount_sum_yi.toFixed(0)} 亿
            </p>
          )}
          {d.basis_percentile && Object.keys(d.basis_percentile).length > 0 && (
            <p className="mt-1 text-[10px] text-slate-600">
              基差分位（近 N 期同窗比较，0=最贴水）：
              {Object.entries(d.basis_percentile).map(([k, v]) => ` T${k.slice(1)} ${v.pct ?? '—'}%`).join(' ·')}
            </p>
          )}
          <p className="mt-1.5 px-1 text-[10px] text-slate-600">
            基差 = IF 主力 − 沪深300 实时 · 东财口径 · 无持仓量面（上游不提供）
          </p>
        </>
      )}
    </SectionCard>
  )
}

function BoardStatsCard({ data }: { data: MarketOverview }) {
  const rows = data.boards ?? []
  return (
    <SectionCard title="分板块涨跌">
      {rows.length === 0 ? (
        <p className="py-2 text-xs text-slate-500">暂无分区数据（等待盘后同步）</p>
      ) : (
        <div className="space-y-1.5">
          {rows.map(r => (
            <div key={r.board} className="flex items-center gap-2 text-[11px]">
              <span className="w-12 shrink-0 text-slate-300">{r.board}</span>
              <span className="w-16 shrink-0 font-mono">
                <span className="text-red-400">{r.up}</span>
                <span className="text-slate-600"> / </span>
                <span className="text-emerald-400">{r.down}</span>
              </span>
              <div className="h-1.5 flex-1 overflow-hidden rounded-full bg-slate-800">
                <div
                  className="h-full rounded-full bg-red-400/80"
                  style={{ width: `${Math.max(0, Math.min(100, r.up_pct))}%` }}
                />
              </div>
              <span className="ml-auto w-16 shrink-0 text-right font-mono text-slate-500">
                {fmtAmountYi(r.amount)}
              </span>
            </div>
          ))}
          <p className="px-1 text-[10px] text-slate-600">红条 = 上涨占比 · 右侧成交额</p>
        </div>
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
      <IndexMinuteCard data={data} />
      <PhaseBanner />
      <BriefingCard data={data} />
      <EmotionStrip data={data} />
      <RadarCard data={data} />
      <ThemeHotCard />
      <BreadthCard data={data} />
      <TrendCard data={data} />
      <VolumeCard data={data} />
      <DistributionCard data={data} />
      <SectorRankCard />
      <BoardFlowCard />
      <IfBasisCard />
      <BoardStatsCard data={data} />
      <LadderPreview data={data} />
      <RankSection data={data} />
      <EntryTiles />
    </div>
  )
}
