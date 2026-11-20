// /api/fund/* 基金端点（FundController，§10.11 移动化）。
// 裸投影 Map { degraded, code, thscode, fund_type, note, profile|points|snapshot }
//（无 COLA 信封）→ client.ts 原样直返；业务失败（FUND-001 400 缺省）为
// HTTP 400 + COLA 信封 → ApiError(code)。类型形状 = FundQryExe 冻结投影，
// 与桌面 custom/fund/api.ts 同形（snake_case）。
import { apiGet } from './client'

export type FundType = 'otc' | 'exchange' | 'reits'

/** 'auto' = 不传 type，由后端按代码后缀/首位推导 */
export type FundTypeParam = FundType | 'auto'

export interface FundManager {
  manager_name: string
  tenure_return_pct: number | null
  tenure_days: number | null
}

export interface FundProfile {
  thscode: string
  ticker: string
  fund_name: string | null
  estab_date_ms: number | null
  mgmt_name: string | null
  manager_name: string | null
  fund_scale: number | null
  unit_nav: number | null
  managers: FundManager[]
}

export interface FundNavPoint {
  nav_date: string
  unit_nav: number | null
  adj_nav: number | null
}

export interface FundSnapshot {
  thscode: string
  ticker: string
  last_price: number | null
  open_price: number | null
  high_price: number | null
  low_price: number | null
  prev_price: number | null
  price_change: number | null
  price_change_ratio_pct: number | null
  volume: number | null
  turnover: number | null
  turnover_ratio_pct: number | null
}

/** 重仓股行（后端已剔无名行；未披露列 null 如实，ADR-0003） */
export interface FundHoldingRow {
  stock_name: string
  thscode: string | null
  hold_ratio: number | null
  security_market_value_rate_pct: number | null
  period_increase_rate_pct: number | null
  investment_rank: number | null
  publish_date_ms: number | null
}

/** 定期披露重仓（endpoints-fund.md §2；披露日期 = 行集最大 publish_date_ms） */
export interface FundHoldings {
  thscode: string
  total_stock_ratio_pct: number | null
  main_industry: string | null
  concentration_ratio: number | null
  publish_date_ms: number | null
  rows: FundHoldingRow[]
}

interface FundPayloadBase {
  degraded: boolean
  code: string
  thscode: string
  fund_type: string | null
  note: string | null
}

export type FundProfileResp = FundPayloadBase & { profile: FundProfile | null }
export type FundNavResp = FundPayloadBase & { points: FundNavPoint[] | null }
export type FundSnapshotResp = FundPayloadBase & { snapshot: FundSnapshot | null }
export type FundHoldingsResp = FundPayloadBase & { holdings: FundHoldings | null }

function typeQuery(type: FundTypeParam): string {
  return type === 'auto' ? '' : `&type=${type}`
}

export const fundApi = {
  /** 基金资料（后端 15min TTL；degraded=true 时 profile=null，note 说明原因） */
  profile: (code: string, type: FundTypeParam = 'auto') =>
    apiGet<FundProfileResp>(`/fund/profile?code=${encodeURIComponent(code)}${typeQuery(type)}`),
  /** 净值历史（days 1..1826 就近映射上游枚举；后端 5min TTL） */
  nav: (code: string, days: number, type: FundTypeParam = 'auto') =>
    apiGet<FundNavResp>(
      `/fund/nav?code=${encodeURIComponent(code)}&days=${days}${typeQuery(type)}`,
    ),
  /** ETF/LOF 场内快照（场外基金 degraded note；后端 60s TTL） */
  snapshot: (code: string, type: FundTypeParam = 'auto') =>
    apiGet<FundSnapshotResp>(`/fund/snapshot?code=${encodeURIComponent(code)}${typeQuery(type)}`),
  /** 定期披露重仓股（后端 1h TTL——披露低频；场外/暂无披露 3002 → degraded note） */
  holdings: (code: string, type: FundTypeParam = 'auto') =>
    apiGet<FundHoldingsResp>(`/fund/holdings?code=${encodeURIComponent(code)}${typeQuery(type)}`),
}
