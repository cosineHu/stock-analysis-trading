// 市场全景 API（mobile-capabilities 票）：GET /api/overview/market 单请求聚合，
// 形状 = OverviewQryExe 投影（snake_case 契约键）。缺料 null 如实渲染「—」，
// zero-shape（冷启动/非交易日空分区）如实空态。
import { apiGet } from './client'

export interface MarketIndex {
  symbol: string
  name: string
  last_price: number | null
  close: number | null
  prev_close: number | null
  change_pct: number | null
  change_amount: number | null
}

export interface Breadth {
  total: number
  up: number
  down: number
  flat: number
  up_pct: number
  down_pct: number
  avg_pct: number
  median_pct: number
  strong_up: number
  strong_down: number
}

export interface DistributionBand {
  label: string
  count: number
  pct: number
}

export interface TierStock {
  symbol: string
  name: string | null
  amount: number
}

export interface LimitTier {
  boards: number
  count: number
  stocks: TierStock[]
}

export interface LimitInfo {
  limit_up: number
  broken: number
  failed: number
  limit_down: number
  max_boards: number
  seal_rate: number | null
  tiers: LimitTier[]
  sealed_ready: boolean
  fake_up: number
  fake_down: number
}

export interface BoardRow {
  board: string
  count: number
  up: number
  down: number
  amount: number
  up_pct: number
}

export interface TopStock {
  symbol: string
  name: string | null
  close: number | null
  change_pct: number | null
  amount: number | null
  turnover_rate: number | null
  board: string
}

export interface Emotion {
  score: number
  label: string
}

export interface MarketOverview {
  as_of: string
  quote_status: {
    enabled: boolean
    running: boolean
    quote_age_ms: number | null
    is_trading_hours: boolean
  }
  indices: MarketIndex[]
  breadth: Breadth
  amount: { total: number; avg: number }
  boards: BoardRow[]
  limit: LimitInfo
  distribution: DistributionBand[]
  /** [M129] 索引签名保留（上游可能加键），但已实现列显式列出——`new_high/new_low`
   *  此前是常量 0，现在是 60 日收盘极值计数；写错键名会退化成 undefined 而不是编译错。 */
  trend: Record<string, number> & {
    above_ma5: number
    above_ma20: number
    above_ma60: number
    above_ma5_pct: number
    above_ma20_pct: number
    above_ma60_pct: number
    new_high: number
    new_low: number
  }
  /** [M129] `vol_ratio` = 平均 5 日量比（全缺时上游回落 1.0）；
   *  `high_vol_ratio` = 量比 ≥ 1.5 的**百分比**（不是家数，对齐上游 high_vol_pct）。 */
  activity: Record<string, number> & {
    avg_turnover: number
    high_turnover: number
    high_vol_ratio: number
    vol_ratio: number
  }
  radar: { key: string; label: string; value: number }[]
  emotion: Emotion
  top_gainers: TopStock[]
  top_losers: TopStock[]
  turnover_leaders: TopStock[]
  active_leaders: TopStock[]
  concept_rank: { leading: unknown[]; lagging: unknown[] }
  industry_rank: { leading: unknown[]; lagging: unknown[] }
}

export const marketApi = {
  overview: () => apiGet<MarketOverview>('/overview/market'),
  // M71 大盘分时（投资科学「上证指数分时」吸收件）：/api/index/minute——东财
  // klt=1 最新会话 live；source=eastmoney:kline_klt1 / unavailable（fail-closed
  // 如实声明）。rows 的 close/volume 可能 null（上游缺失原样，不补零）。
  indexMinute: (symbol: string) =>
    apiGet<IndexMinuteResponse>(`/index/minute?symbol=${encodeURIComponent(symbol)}`),
  // M72 板块资金流排行（投资科学「资金流入」列吸收件）：东财 clist f62——
  // 东财板块体系（BK 代码），与 THS 板块口径不同源。main_net 单位元。
  sectorFlow: (tag: 'industry' | 'concept', limit = 10) =>
    apiGet<SectorFlowResponse>(
      `/overview/sector-flow?tag=${tag}&limit=${limit}`,
    ),
  // M82 股指期货简报（wangwang-etf IF 板块吸收件）：IF 主力快照 + 沪深300
  // 基差 + 活跃度窗口；fail-closed + last-good（stale 如实标注）。无持仓量面。
  futuresIfBrief: () => apiGet<FuturesIfBriefResponse>('/futures/if-brief'),
}

/** M82：IF 股指期货简报（available=false = 上游不可得且无 last-good，不臆造）。 */
export interface FuturesIfBriefResponse {
  available: boolean
  note?: string
  stale?: boolean
  if?: {
    code?: string
    name?: string
    price?: number
    change_pct?: number
    open?: number
    high?: number
    low?: number
    volume?: number
    amount_yi?: number
  }
  csi300?: { price?: number; change_pct?: number }
  basis?: { points?: number; pct?: number; state?: string }
  activity_window?: { days?: number; volume_sum?: number; amount_sum_yi?: number }
  /** M83 基差历史分位（t4/t10；空对象 = 序列不足如实缺窗）。 */
  basis_percentile?: { [window: string]: { samples?: number; rank?: number; pct?: number } }
  quoted_at?: string
}

export interface SectorFlowRow {
  name: string
  code: string
  change_pct: number | null
  main_net: number | null
  main_net_ratio: number | null
}

export interface SectorFlowResponse {
  tag: 'industry' | 'concept'
  available: boolean
  rows: SectorFlowRow[]
  source: string
}

export interface IndexMinuteRow {
  datetime: string
  open: number | null
  close: number | null
  high: number | null
  low: number | null
  volume: number | null
  amount: number | null
}

export interface IndexMinuteResponse {
  symbol: string
  name: string
  /** 会话日（东财末根 bar 前缀）；source=unavailable 时为 null */
  date: string | null
  /** 昨收（分时基准线用；上游未给为 null——键缺不造） */
  pre_close: number | null
  rows: IndexMinuteRow[]
  source: string
}
