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
  trend: Record<string, number>
  activity: Record<string, number>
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
}
