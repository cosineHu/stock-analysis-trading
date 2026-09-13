// /api/stock/detail 客户端 — 个股详情扩展页私有（vendor 0 diff：不写入 lib/api.ts）。
// 按 heatmap/fund api.ts 同构惯例：fetch + 同源 /api 前缀 + COLA 失败信封解包。
// 后端 = StockDetailTspController（原生 JSON 无 COLA 包装；业务错误 HTTP 4xx +
// Spring 默认错误体或 COLA 信封）。

export class StockDetailApiError extends Error {
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'StockDetailApiError'
    this.code = code
  }
}

export interface StockDetailQuote {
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

export interface StockDetailIndicators {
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

export interface StockDetailConcept {
  name: string
  change_pct: number | null
  /** 题材相位（DSA 口径）：≥3 accelerating / >0 warming / ≤0 cooling / null unknown */
  phase?: string | null
}

/** 个股板块位置（主题材 + 相位；stock_role 无数据源恒 unknown 诚实注记） */
export interface StockDetailMarketPosition {
  available: boolean
  primary_theme: { name: string; change_pct: number; phase: string; rank: number } | null
  stock_role: string
  note?: string
}

export interface StockDetailUnavailable {
  available: false
  note: string
}

export interface StockDetailFinanceGroup {
  key: string
  label: string
  items: { label: string; value: string }[]
}

export interface StockDetailIncome {
  operating_income: number | null
  parent_holder_net_profit: number | null
  basic_eps: number | null
  period_end_ms: number | null
}

/** 估值快照（fuyao endpoints-valuations.md §1；null/负数如实透传不补零） */
export interface StockDetailValuation {
  available: boolean
  note?: string
  pe_ttm?: number | null
  pe_mrq?: number | null
  pb_mrq?: number | null
  ps_ttm?: number | null
  pcf_ttm?: number | null
}

/** 分红送股事件（fuyao 复权因子事件流前 8 条，除权日降序） */
export interface StockDetailDividendEvent {
  ex_date: string | null
  dividend_per_share?: number
  per_share_bonus?: number
}

export interface StockDetail {
  symbol: string
  name: string
  available: boolean
  note?: string
  trade_date?: string
  quote?: StockDetailQuote
  indicators?: StockDetailIndicators
  concepts?: StockDetailConcept[]
  market_position?: StockDetailMarketPosition
  finance?:
    | (StockDetailUnavailable)
    | {
        available: true
        report: string
        groups: StockDetailFinanceGroup[]
        income: StockDetailIncome | null
      }
  /** 资金流向（东财 push2his 日K，最新一日+5 日主力合计；元） */
  fund_flow?:
    | StockDetailUnavailable
    | {
        available: true
        trade_date: string
        main_net: number | null
        main_net_ratio: number | null
        super_large_net: number | null
        large_net: number | null
        medium_net: number | null
        small_net: number | null
        close: number | null
        change_pct: number | null
        main_net_5d: number | null
        days: number
      }
  /** 机构持仓（东财十大流通股东中的机构，最新报告期；占比百分数） */
  institution?:
    | StockDetailUnavailable
    | {
        available: true
        report_date: string
        holders: {
          name: string
          org_type: string
          free_ratio_pct: number | null
          hold_value: number | null
          change_type: string | null
        }[]
        count: number
        free_ratio_sum: number | null
      }
  /** 最新资讯（东财个股公告 top 8） */
  news?:
    | StockDetailUnavailable
    | {
        available: true
        items: { title: string; notice_date: string | null; art_code: string | null }[]
      }
  valuation?: StockDetailValuation
  dividends?: {
    available: boolean
    note?: string
    events?: StockDetailDividendEvent[]
  }
}

export async function stockDetailRequest<T>(path: string): Promise<T> {
  const res = await fetch(path, { headers: { Accept: 'application/json' } })
  const text = await res.text()
  let body: Record<string, unknown> | null = null
  try {
    body = JSON.parse(text)
  } catch {
    /* 非 JSON 错误面 */
  }
  if (!res.ok) {
    const msg =
      (body?.message as string) || (body?.errMessage as string) || `${res.status} ${res.statusText}`
    throw new StockDetailApiError(msg, (body?.errCode as string) ?? '')
  }
  return body as T
}

export const stockDetailApi = {
  detail: (symbol: string) =>
    stockDetailRequest<StockDetail>(`/api/stock/detail?symbol=${encodeURIComponent(symbol)}`),
}
