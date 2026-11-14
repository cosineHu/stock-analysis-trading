// /api/etf/* 客户端 — §四十一「ETF 看板」扩展页私有（vendor 0 diff：不写入
// lib/api.ts）。
//
// 后端为本仓 Java COLA 端点（EtfBoardController，ADR-0009 workbench 查询面）：
// 成功响应为裸投影 Map { as_of, total, rows }（无 COLA SingleResponse 包装）；
// 业务失败为 HTTP 400 + COLA 信封 { success, errCode, errMessage, message,
// detail }。按 fund/api.ts 同构惯例（fetch + JSON + 同源 /api 前缀 + COLA
// 失败信封解包）实现本扩展私有薄封装。会话鉴权 = cookie（同源 fetch 默认
// 携带）。行键 snake_case 由后端 record @JsonProperty 显式映射，前端原样使用。
//
// 数据口径（§四十一）：看板端点纯本地数据面投影（零外呼）——看板是已同步
// 数据的真实视图；目录有而行情缺 → 行情列 null（不补零）。行详情的实时
// 快照复用既有 /api/fund/snapshot 场内档（fund_type=exchange，fund 扩展同
// 端点），日K 明细走 vendor lib 的 api.klineDaily（面路由）——本文件封装
// 看板自身端点 + 快照复用薄壳。

export class EtfApiError extends Error {
  /** COLA errCode；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'EtfApiError'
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

async function etfRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (typeof init?.body === 'string') headers['Content-Type'] = 'application/json'
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const res = await fetch(path, { ...init, headers })
  let body: (ColaEnvelope & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch { /* 非 JSON 响应体：走下方 HTTP 状态分支 */ }
  const fail = (fallback: string): EtfApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new EtfApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  if (body && body.success === false) throw fail('业务处理失败')
  return body as T
}

// ===== 类型（形状 = EtfBoardQryExe 冻结契约投影，snake_case） =====

/** 看板行 — EtfBoardQryExe.BoardRow（null=未同步不补零） */
export interface EtfBoardRow {
  symbol: string
  name: string | null
  close: number | null
  change_pct: number | null
  volume: number | null
  amount: number | null
}

/** 看板裸投影顶层（as_of = kline_etf_enriched 最新分区日期，冷启动 null） */
export interface EtfBoardResp {
  as_of: string | null
  total: number
  rows: EtfBoardRow[]
}

/** /api/fund/snapshot 裸投影（etf 看板复用其场内档；snapshot 字段节选页面所需） */
export interface EtfSnapshotResp {
  degraded: boolean
  code: string
  thscode: string
  note: string | null
  snapshot: {
    last_price: number | null
    prev_price: number | null
    price_change: number | null
    price_change_ratio_pct: number | null
    volume: number | null
    turnover: number | null
  } | null
}

// ===== API surface =====

export const etfApi = {
  /** 看板（零外呼本地投影；行情列 null=该标的当日未同步） */
  board: () => etfRequest<EtfBoardResp>('/api/etf/board'),
  /** 单标的场内实时快照（复用 /api/fund/snapshot exchange 档；degraded=true
   * 时 snapshot=null，note 说明原因——上游未就绪如实透出） */
  snapshot: (thscode: string) => {
    const code = thscode.split('.')[0] ?? thscode
    return etfRequest<EtfSnapshotResp>(
      `/api/fund/snapshot?code=${encodeURIComponent(code)}&type=exchange`,
    )
  },
}

// ===== 扩展私有查询键（前缀 'etf' 独立于 lib/queryKeys.ts 的 QK） =====

export const etfQK = {
  root: ['etf'] as const,
  board: () => ['etf', 'board'] as const,
  snapshot: (thscode: string) => ['etf', 'snapshot', thscode] as const,
}
