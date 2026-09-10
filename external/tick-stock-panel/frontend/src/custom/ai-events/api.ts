// /api/events/* 客户端 — 票 M8「事件日历」扩展页私有（vendor 0 diff：不写入 lib/api.ts）。
//
// 后端为本仓 Java COLA 端点族（票 M8-01/01b/02, EventController）：成功响应为自定义 Map
// 形状（日历 {window,events,benchmark_today} / 录入 {id} / 详情 {event,analysis} /
// analyze {reused,analysis,verdict_degraded} / 预约披露 {date,degraded,note,items}），
// 业务失败为 HTTP 4xx + COLA 信封 { success, errCode, errMessage, message, detail }
//（errCode ∈ EVT-001/EVT-403/EVT-NF/EVT-LLM）。按 ai-research/api.ts 同构实现本扩展
// 私有薄封装。会话鉴权 = cookie（同源 fetch 默认携带）。

export class AiEventsApiError extends Error {
  /** COLA errCode（如 EVT-001 / EVT-403 / EVT-NF / EVT-LLM）；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'AiEventsApiError'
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

async function aiEventsRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (typeof init?.body === 'string') headers['Content-Type'] = 'application/json'
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const res = await fetch(path, { ...init, headers })
  let body: (ColaEnvelope & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch { /* 非 JSON 响应体：走下方 HTTP 状态分支 */ }
  const fail = (fallback: string): AiEventsApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new AiEventsApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  if (body && body.success === false) throw fail('业务处理失败')
  return body as T
}

// ===== 类型（形状 = EventController 投影，snake_case） =====

export interface CalendarEvent {
  id: string
  kind: string
  title: string
  start: string
  end: string
  scope: string | null
  source: 'rule' | 'manual'
  note: string | null
}

export interface BenchmarkToday {
  available: boolean
  note: string
}

export interface CalendarView {
  window: { start: string; end: string }
  events: CalendarEvent[]
  benchmark_today: BenchmarkToday
}

export interface EventDetail {
  event: Omit<CalendarEvent, 'kind'> & { kind: string }
  analysis: {
    verdict: {
      direction?: string
      intensity?: number
      beneficiary_sectors?: string[]
      adverse_sectors?: string[]
      logic_chain?: string
      confidence?: string
      risk_notice?: string
    } | null
    provenance: {
      data_coverage?: number
      confidence?: string
      generated_at?: string
      model?: string
      risk_notice?: string
    } | null
  }
}

export interface EarningsRow {
  symbol: string
  name: string
  secucode: string | null
  report_name: string | null
  appoint_date: string | null
  actual_date: string | null
  is_published: boolean
  market: string | null
  board: string | null
}

export interface EarningsView {
  date: string
  degraded: boolean
  note: string | null
  items: EarningsRow[]
}

export const aiEventsApi = {
  calendar(start: string, end: string): Promise<CalendarView> {
    const qs = new URLSearchParams({ start, end })
    return aiEventsRequest(`/api/events/calendar?${qs}`)
  },
  createManual(body: { title: string; date: string; scope?: string; note?: string }): Promise<{ id: string }> {
    return aiEventsRequest('/api/events', { method: 'POST', body: JSON.stringify(body) })
  },
  detail(id: string): Promise<EventDetail> {
    return aiEventsRequest(`/api/events/${encodeURIComponent(id)}`)
  },
  analyze(id: string): Promise<{ reused: boolean; verdict_degraded?: boolean; analysis?: EventDetail['analysis'] }> {
    return aiEventsRequest(`/api/events/${encodeURIComponent(id)}/analyze`, { method: 'POST' })
  },
  earningsByDate(date: string): Promise<EarningsView> {
    return aiEventsRequest(`/api/events/earnings?date=${encodeURIComponent(date)}`)
  },
}

/** 查询键前缀（扩展内自管，避免 vendor queryKeys 碰撞）。 */
export const aiEventsQK = 'ai-events'
