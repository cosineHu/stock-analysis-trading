// /api/track/* 客户端 — 票 M4-10 策略观察扩展页私有（vendor 0 diff：不写入 lib/api.ts）。
//
// 后端为本仓 Java COLA 端点族（票 M4-09, TrackController）：响应统一 SingleResponse
// 包装 { success, data, errCode, errMessage }；业务失败为 HTTP 400/401 + 同形结构
// （GlobalExceptionHandler 附加 message/detail 同值字段）。与上游 FastAPI 直返形状
// 不同，lib/api.ts 的 request 不解包 COLA 信封，故此处按其惯例（fetch + JSON +
// 同源 /api 前缀）实现本扩展私有薄封装；查询键前缀 'stock-observe' 扩展内自管
// （lib/queryKeys.ts 为 vendor 核心文件，前缀独立无碰撞）。

export class TrackApiError extends Error {
  /** COLA errCode（如 TRACK-006）；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'TrackApiError'
    this.code = code
  }
}

interface ColaSingleResponse<T> {
  success?: boolean
  data?: T
  errCode?: string
  errMessage?: string
  /** GlobalExceptionHandler 兼容附加（TSP 前端读 detail/message 渲染） */
  message?: string
  detail?: string
}

async function trackRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers: Record<string, string> = { 'Content-Type': 'application/json' }
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const res = await fetch(path, { ...init, headers })
  let body: (ColaSingleResponse<T> & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch { /* 非 JSON 响应体：走下方 HTTP 状态分支 */ }
  const fail = (fallback: string): TrackApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new TrackApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  // COLA success=false（HTTP 200 携带业务失败）分支
  if (body && body.success !== true) throw fail('业务处理失败')
  return body?.data as T
}

// ===== 类型（形状 = TrackRegistrationExe.vo / TrackObserveQryExe 装配） =====

export type TrackRegistrationStatus = 'ACTIVE' | 'PAUSED'

export interface TrackRegistrationParams {
  strategy_ref?: string
  entry_strategies?: string[]
  exit_strategies?: string[]
  params?: Record<string, unknown> | null
  symbols?: string[] | null
  start_date?: string | null
  matcher?: Record<string, unknown>
  [key: string]: unknown
}

/** 注册 VO — TrackRegistrationExe.vo；快照损坏（外部脏写）时 params=null + params_broken=true */
export interface TrackRegistration {
  id: number
  user_id: number
  strategy_ref: string
  status: TrackRegistrationStatus
  created_at: string
  updated_at: string
  params: TrackRegistrationParams | null
  params_broken?: boolean
}

/** 引擎 EquityPoint（date/value/cash/positions/exposure），points 升序 */
export interface TrackEquityPoint {
  date: string
  value: number
  cash?: number | null
  /** 持仓只数（非持仓明细） */
  positions?: number | null
  /** 仓位占比 0-1 */
  exposure?: number | null
}

export interface TrackEquityCurve {
  registration_id: number
  points: TrackEquityPoint[]
}

/** 持仓行 — OpenPosition 键原样（TrackRunExe.openPositionsOf） */
export interface TrackPosition {
  symbol: string
  name?: string | null
  entry_date: string
  entry_price: number
  shares: number
  entry_value: number
  hold_days: number
}

export interface TrackPositionsResponse {
  registration_id: number
  /** 最新记账交易日；无记账为 null（空态） */
  as_of: string | null
  positions: TrackPosition[]
  /** 最新一日净值快照（value/cash/positions/exposure）；无记账为 null */
  equity: Pick<TrackEquityPoint, 'value' | 'cash' | 'positions' | 'exposure'> | null
  positions_count: number | null
}

export type TrackSignalDirection = 'BUY' | 'SELL'

/** 信号流水行 — BUY detail: name/price/shares/value/signal_date/score；
 *  SELL detail 另有 pnl_pct/pnl_amount/reason/duration/blocked_exit_days */
export interface TrackSignal {
  id: number
  registration_id: number
  trade_date: string
  symbol: string
  direction: TrackSignalDirection
  detail: Record<string, unknown>
}

export interface TrackSignalsResponse {
  registration_id: number
  signals: TrackSignal[]
}

/** detail 数值字段安全读取（jsonb 反解为 Record<string, unknown>） */
export function detailNumber(detail: Record<string, unknown>, key: string): number | null {
  const v = detail[key]
  return typeof v === 'number' && Number.isFinite(v) ? v : null
}

/** detail 文本字段安全读取 */
export function detailText(detail: Record<string, unknown>, key: string): string | null {
  const v = detail[key]
  return typeof v === 'string' && v.length > 0 ? v : null
}

function buildQuery(params: Record<string, string | number | undefined | null>): string {
  const sp = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) {
    if (v != null && v !== '') sp.set(k, String(v))
  }
  const qs = sp.toString()
  return qs ? `?${qs}` : ''
}

// ===== API surface（TrackController 端点族） =====

export const trackApi = {
  listRegistrations: () =>
    trackRequest<TrackRegistration[]>('/api/track/registrations'),
  pauseRegistration: (id: number) =>
    trackRequest<TrackRegistration>(`/api/track/registrations/${id}/pause`, { method: 'POST' }),
  resumeRegistration: (id: number) =>
    trackRequest<TrackRegistration>(`/api/track/registrations/${id}/resume`, { method: 'POST' }),
  deleteRegistration: (id: number) =>
    trackRequest<null>(`/api/track/registrations/${id}`, { method: 'DELETE' }),
  equityCurve: (id: number, range?: { from?: string | null; to?: string | null }) =>
    trackRequest<TrackEquityCurve>(
      `/api/track/registrations/${id}/equity${buildQuery(range ?? {})}`,
    ),
  positions: (id: number) =>
    trackRequest<TrackPositionsResponse>(`/api/track/registrations/${id}/positions`),
  signals: (id: number, opts?: { from?: string | null; to?: string | null; limit?: number }) =>
    trackRequest<TrackSignalsResponse>(
      `/api/track/registrations/${id}/signals${buildQuery(opts ?? {})}`,
    ),
}

// ===== 扩展私有查询键（前缀 'stock-observe' 独立于 lib/queryKeys.ts 的 QK） =====

export const trackQK = {
  /** 整扩展失效根键（操作成功后 invalidate 用） */
  root: ['stock-observe'] as const,
  registrations: ['stock-observe', 'registrations'] as const,
  equity: (id: number | null, from: string | null) =>
    ['stock-observe', 'equity', id, from ?? 'all'] as const,
  positions: (id: number | null) => ['stock-observe', 'positions', id] as const,
  signals: (id: number | null, limit: number) => ['stock-observe', 'signals', id, limit] as const,
}
