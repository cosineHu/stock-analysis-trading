// /api/fund/* 客户端 — §10.11「基金」扩展页私有（vendor 0 diff：不写入 lib/api.ts）。
//
// 后端为本仓 Java COLA 端点（FundController，ADR-0009 workbench 查询面）：成功
// 响应为裸投影 Map { degraded, code, thscode, fund_type, note, profile|points|snapshot }
// （无 COLA SingleResponse 包装）；业务失败（参数非法 FUND-001）为 HTTP 400 +
// COLA 信封 { success, errCode, errMessage, message, detail }。按 heatmap/api.ts
// 同构惯例（fetch + JSON + 同源 /api 前缀 + COLA 失败信封解包）实现本扩展私有薄
// 封装。会话鉴权 = cookie（同源 fetch 默认携带）。查询键前缀 'fund' 扩展内自管。
// 行键 snake_case 由后端 record @JsonProperty 显式映射，前端原样使用。

export type FundType = 'otc' | 'exchange' | 'reits'

/** 'auto' = 不传 type，由后端按代码后缀/首位推导 */
export type FundTypeParam = FundType | 'auto'

export class FundApiError extends Error {
  /** COLA errCode（如 FUND-001）；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'FundApiError'
    this.code = code
  }
}

interface ColaEnvelope {
  success?: boolean
  errCode?: string
  errMessage?: string
  message?: string
  detail?: string
}

async function fundRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (typeof init?.body === 'string') headers['Content-Type'] = 'application/json'
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const res = await fetch(path, { ...init, headers })
  let body: (ColaEnvelope & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch { /* 非 JSON 响应体：走下方 HTTP 状态分支 */ }
  const fail = (fallback: string): FundApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new FundApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  if (body && body.success === false) throw fail('业务处理失败')
  return body as T
}

// ===== 类型（形状 = FundQryExe 冻结契约投影，snake_case） =====

/** 基金经理行 — FundQryExe.ManagerView */
export interface FundManager {
  manager_name: string
  tenure_return_pct: number | null
  tenure_days: number | null
}

/** 基金资料 — FundQryExe.ProfileView（页面资料卡字段；null=上游未披露不补零） */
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

/** 单个净值点 — FundQryExe.NavPoint（unit/adj 缺列如实 null） */
export interface FundNavPoint {
  nav_date: string
  unit_nav: number | null
  adj_nav: number | null
}

/** ETF/LOF 场内快照 — FundQryExe.SnapshotRow */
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

/** 裸投影顶层（三端点共用形状；body 键分别为 profile/points/snapshot） */
interface FundPayloadBase {
  degraded: boolean
  code: string
  thscode: string
  fund_type: string | null
  note: string | null
}

export type FundProfileResp = FundPayloadBase & { profile: FundProfile | null }

/** 定期披露重仓股行（hold_ratio 百分数原值 8.88=8.88%；publish 毫秒原样） */
export interface FundHolding {
  stock_name: string
  thscode: string | null
  hold_ratio: number | null
  security_market_value_rate_pct: number | null
  period_increase_rate_pct: number | null
  investment_rank: number | null
  publish_date_ms: number | null
}

/** 持仓详情投影（定期披露口径非实时组合） */
export interface FundHoldings {
  thscode: string
  total_stock_ratio_pct: number | null
  main_industry: string | null
  concentration_ratio: number | null
  publish_date_ms: number | null
  rows: FundHolding[]
}
export type FundHoldingsResp = FundPayloadBase & { holdings: FundHoldings | null }
export type FundNavResp = FundPayloadBase & { points: FundNavPoint[] | null }
export type FundSnapshotResp = FundPayloadBase & { snapshot: FundSnapshot | null }

// ===== API surface（FundController 端点；TTL 缓存在后端 exe 层） =====

export const fundApi = {
  /** 基金资料（后端 15min TTL；degraded=true 时 profile=null，note 说明原因） */
  profile: (code: string, type: FundTypeParam) =>
    fundRequest<FundProfileResp>(
      `/api/fund/profile?code=${encodeURIComponent(code)}${typeQuery(type)}`,
    ),
  /** 净值历史（days 1..1826 就近映射上游固定枚举 range；后端 300s TTL） */
  nav: (code: string, days: number, type: FundTypeParam) =>
    fundRequest<FundNavResp>(
      `/api/fund/nav?code=${encodeURIComponent(code)}&days=${days}${typeQuery(type)}`,
    ),
  /** ETF/LOF 场内快照（场外基金 degraded note——3004 无场内行情；后端 60s TTL） */
  snapshot: (code: string, type: FundTypeParam) =>
    fundRequest<FundSnapshotResp>(
      `/api/fund/snapshot?code=${encodeURIComponent(code)}${typeQuery(type)}`,
    ),
  /** 定期披露重仓股（3002 暂无披露 degraded note；后端 1h TTL） */
  holdings: (code: string, type: FundTypeParam) =>
    fundRequest<FundHoldingsResp>(
      `/api/fund/holdings?code=${encodeURIComponent(code)}${typeQuery(type)}`,
    ),
}

function typeQuery(type: FundTypeParam): string {
  return type === 'auto' ? '' : `&type=${type}`
}

// ===== 扩展私有查询键（前缀 'fund' 独立于 lib/queryKeys.ts 的 QK） =====

export const fundQK = {
  root: ['fund'] as const,
  profile: (code: string, type: FundTypeParam) => ['fund', 'profile', code, type] as const,
  nav: (code: string, days: number, type: FundTypeParam) => ['fund', 'nav', code, days, type] as const,
  snapshot: (code: string, type: FundTypeParam) => ['fund', 'snapshot', code, type] as const,
  holdings: (code: string, type: FundTypeParam) => ['fund', 'holdings', code, type] as const,
}
