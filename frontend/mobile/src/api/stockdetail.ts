// 个股详情 API（stock-detail-groups 票）：GET /api/stock/detail 单请求聚合，
// 形状 = StockDetailQryExe 投影（snake_case）。无数据源区块 available=false
// 如实渲染「暂未接通」，绝不补零。
import { apiDelete, apiGet, apiPost } from './client'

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
  /** 题材相位（DSA 口径）：≥3 accelerating / >0 warming / ≤0 cooling / null unknown */
  phase?: string | null
}

/** 个股板块位置（主题材 + 相位；stock_role 无数据源恒 unknown 诚实注记） */
export interface DetailMarketPosition {
  available: boolean
  primary_theme: { name: string; change_pct: number; phase: string; rank: number } | null
  stock_role: string
  note?: string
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
  market_position?: DetailMarketPosition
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
  /** 资金流向（东财 push2his 日K，最新一日+5 日主力合计；元） */
  fund_flow?: {
    available: boolean
    note?: string
    trade_date?: string
    main_net?: number | null
    main_net_ratio?: number | null
    super_large_net?: number | null
    large_net?: number | null
    medium_net?: number | null
    small_net?: number | null
    close?: number | null
    change_pct?: number | null
    main_net_5d?: number | null
    days?: number
  }
  /** 机构持仓（东财 datacenter 十大流通股东中的机构，最新报告期；占比百分数） */
  institution?: {
    available: boolean
    note?: string
    report_date?: string
    holders?: {
      name: string
      org_type: string
      free_ratio_pct: number | null
      hold_value: number | null
      change_type: string | null
    }[]
    count?: number
    free_ratio_sum?: number | null
  }
  /** 最新资讯（东财个股公告 top 8） */
  news?: {
    available: boolean
    note?: string
    items?: { title: string; notice_date: string | null; art_code: string | null }[]
  }
  /** 估值快照（fuyao endpoints-valuations.md §1；null/负数如实透传不补零） */
  valuation?: {
    available: boolean
    note?: string
    pe_ttm?: number | null
    pe_mrq?: number | null
    pb_mrq?: number | null
    ps_ttm?: number | null
    pcf_ttm?: number | null
  }
  /** 分红送股（fuyao 复权因子事件流前 8 条，除权日降序） */
  dividends?: {
    available: boolean
    note?: string
    events?: {
      ex_date: string | null
      dividend_per_share?: number
      per_share_bonus?: number
    }[]
  }
}

export const stockDetailApi = {
  detail: (symbol: string) =>
    apiGet<StockDetail>(`/stock/detail?symbol=${encodeURIComponent(symbol)}`),
}

// ── M73 个股研报历史（投资科学「股票投研」页吸收件）：/api/stock-analysis/
// reports 三端点（vendor 桌面在用，移动端此前零消费——与 M64 复盘报告历史
// 完全同构）。STOCK kind 存 ai_stock_reports.json，后端补 id/created_at。
export interface StockReport {
  id?: string
  as_of?: string
  symbol?: string
  content?: string
  created_at?: string
}

export const stockReportApi = {
  reports: () => apiGet<{ reports: StockReport[] }>('/stock-analysis/reports'),
  save: (report: { as_of?: string; symbol?: string; content: string }) =>
    apiPost<{ ok: boolean; report: StockReport }>('/stock-analysis/reports', report),
  remove: (id: string) =>
    apiDelete<{ ok: boolean }>(`/stock-analysis/reports/${encodeURIComponent(id)}`),
}

// ── M89 财务分析报告历史：/api/financials/reports 三端点（FINANCIAL kind，
// 存 ai_reports.json；与 M73 个股研报、M64 复盘历史同构，差别是载荷带
// periods/summary——桌面 vendor 的 AiFinancialReport 字段面）。
export interface FinancialReport {
  id?: string
  symbol?: string
  name?: string
  focus?: string
  periods?: number
  summary?: string
  content?: string
  created_at?: string
}

export const financialReportApi = {
  reports: () => apiGet<{ reports: FinancialReport[] }>('/financials/reports'),
  save: (report: {
    symbol?: string
    name?: string
    focus?: string
    periods?: number
    summary?: string
    content: string
  }) => apiPost<{ ok: boolean; report: FinancialReport }>('/financials/reports', report),
  remove: (id: string) =>
    apiDelete<{ ok: boolean }>(`/financials/reports/${encodeURIComponent(id)}`),
}

// ── M112 财务摘要：/api/financials/metrics?symbol=（桌面未消费，移动端首个
// 消费者）。行是 Map 投影（parquet 列名为运行期键），列集由 FinancialSyncExe
// 的 METRICS_FIELD_MAP 定：symbol/period_end/announce_date + eps_basic/bps +
// roe/roa/gross_margin/net_margin/debt_to_asset_ratio/revenue_yoy/
// net_income_yoy/operating_cash_to_revenue/inventory_turnover。
// **恒单期**（最新披露期一行）；上游值为百分数数值（89.5552 = 89.56%，
// 因子注册表 desc "(%)" 为证），EPS/BPS 为元。缺键如实「—」。
export interface FinancialMetricsRow {
  symbol?: string
  period_end?: string | null
  announce_date?: string | null
  eps_basic?: number | null
  bps?: number | null
  roe?: number | null
  roa?: number | null
  gross_margin?: number | null
  net_margin?: number | null
  debt_to_asset_ratio?: number | null
  revenue_yoy?: number | null
  net_income_yoy?: number | null
  operating_cash_to_revenue?: number | null
  inventory_turnover?: number | null
}

export const financialMetricsApi = {
  metrics: (symbol: string) =>
    apiGet<{ data: FinancialMetricsRow[] }>(
      `/financials/metrics?symbol=${encodeURIComponent(symbol)}`,
    ),
}

// ── M114 财务表同步状态（SyncPage 状态卡）：五表 rows/symbols + last_sync +
// syncing 单飞标志（FIN-501 后台虚拟线程）。available=false 表示任何表都没数据。
export interface FinancialStatus {
  available: boolean
  tables: Record<string, { rows: number; symbols: number }>
  last_sync: Record<string, unknown>
  syncing: boolean
}

export const financialSyncApi = {
  status: () => apiGet<FinancialStatus>('/financials/status'),
}

// ── M116 利润表多期（财务趋势单季还原的数据源）：GET /financials/income?symbol=
// 返回该标的全部已同步期次（首装 8 期）；revenue/net_income 为**年初至今累计**
// 元值——单季还原在 lib/financialTrend.ts（差分 + 基期在位守卫）。
export interface IncomeRowLite {
  period_end?: string | null
  revenue?: number | string | null
  net_income?: number | string | null
  basic_eps?: number | string | null
}

export const financialIncomeApi = {
  bySymbol: (symbol: string) =>
    apiGet<{ data: IncomeRowLite[] }>(`/financials/income?symbol=${encodeURIComponent(symbol)}`),
}

// ── M117 资产负债表 / 现金流量表多期（移动端「资产负债 & 现金流」卡的源）──
// balance_sheet 是**时点值**（期末余额），cash_flow 是**年初至今累计值**——
// 两者口径不同，卡片里分别标注，不混排成一条曲线。缺列如实 undefined → 「—」。
export interface BalanceSheetRowLite {
  period_end?: string | null
  total_assets?: number | string | null
  total_liabilities?: number | string | null
  total_equity?: number | string | null
  cash_and_equivalents?: number | string | null
  accounts_receivable?: number | string | null
  total_current_assets?: number | string | null
  total_non_current_assets?: number | string | null
}

export interface CashFlowRowLite {
  period_end?: string | null
  net_operating_cash_flow?: number | string | null
  net_investing_cash_flow?: number | string | null
  net_financing_cash_flow?: number | string | null
  capex?: number | string | null
  net_cash_change?: number | string | null
}

export const financialTablesApi = {
  balanceSheet: (symbol: string) =>
    apiGet<{ data: BalanceSheetRowLite[] }>(`/financials/balance-sheet?symbol=${encodeURIComponent(symbol)}`),
  cashFlow: (symbol: string) =>
    apiGet<{ data: CashFlowRowLite[] }>(`/financials/cash-flow?symbol=${encodeURIComponent(symbol)}`),
}
