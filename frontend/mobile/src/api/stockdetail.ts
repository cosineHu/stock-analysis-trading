// 个股详情 API（stock-detail-groups 票）：GET /api/stock/detail 单请求聚合，
// 形状 = StockDetailQryExe 投影（snake_case）。无数据源区块 available=false
// 如实渲染「暂未接通」，绝不补零。
import { apiGet } from './client'

export interface DetailQuote {
  close: number
  prev_close: number | null
  change_pct: number | null
  open: number
  high: number
  low: number
  volume: number | null
  amount: number | null
  turnover_rate: number | null
  trade_date: string
}

export interface DetailIndicators {
  ma5?: number | null
  ma10?: number | null
  ma20?: number | null
  ma30?: number | null
  ma60?: number | null
  vol_ma5?: number | null
  vol_ratio_5d?: number | null
  limit_up_streak: number
  limit_down_streak: number
}

export interface DetailConcept {
  name: string
  change_pct: number | null
}

export interface StockDetail {
  symbol: string
  name: string
  available: boolean
  note?: string
  trade_date?: string
  quote?: DetailQuote
  indicators?: DetailIndicators
  concepts?: DetailConcept[]
  finance?: {
    available: boolean
    note?: string
    report?: string
    groups?: { key: string; label: string; items: { label: string; value: string }[] }[]
    income?: {
      operating_income: number | null
      parent_holder_net_profit: number | null
      basic_eps: number | null
      period_end_ms: number | null
    } | null
  }
  fund_flow?: { available: boolean; note: string }
  institution?: { available: boolean; note: string }
  news?: { available: boolean; note: string }
}

export const stockDetailApi = {
  detail: (symbol: string) =>
    apiGet<StockDetail>(`/stock/detail?symbol=${encodeURIComponent(symbol)}`),
}
