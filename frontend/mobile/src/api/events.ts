// /api/events/* 事件日历端点族（EventController，M8 票05 移动化）。
// 成功响应为后端裸 Map 形状（日历 {window,events,benchmark_today} / 录入 {id} /
// 详情 {event,analysis|null} / analyze {reused,analysis?,verdict_degraded} /
// 预约披露 {date,degraded,note,items}），无 COLA success 包装 → client.ts 直返；
// 业务失败 HTTP 4xx + COLA 信封（EVT-001/EVT-403/EVT-NF/EVT-LLM）→ ApiError(code)。
// 与桌面 ai-events/api.ts 同形；移动端复用共享 client.ts（401 统一跳登录），
// 不再私有 clone fetch。类型形状 = EventController 投影（snake_case）。
import { apiGet, apiPost } from './client'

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

/** 盘前风向标（available=false 时 note 为人读文案；true 时后端存原始快照 JSON，页面不渲染） */
export interface BenchmarkToday {
  available: boolean
  note: string
}

export interface CalendarView {
  window: { start: string; end: string }
  events: CalendarEvent[]
  benchmark_today: BenchmarkToday
}

/** verdict/provenance 五元组键序 = EventAnalysisExe LLM 冻结投影 */
export interface EventVerdict {
  direction?: string
  intensity?: number
  beneficiary_sectors?: string[]
  adverse_sectors?: string[]
  logic_chain?: string
  confidence?: string
  risk_notice?: string
}

export interface EventProvenance {
  data_coverage?: number
  confidence?: string
  generated_at?: string
  model?: string
  risk_notice?: string
}

/** 后端 analysis 为 null（未分析）或 {verdict, provenance}（详 EventController#detail） */
export interface EventDetail {
  event: CalendarEvent
  analysis: { verdict: EventVerdict; provenance: EventProvenance } | null
}

export interface AnalyzeResult {
  reused: boolean
  verdict_degraded?: boolean
  analysis?: { verdict: EventVerdict; provenance: EventProvenance }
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

export const eventsApi = {
  /** 日历窗口（后端缺省今日→+90 天；倒序容错自动交换） */
  calendar: (start: string, end: string) =>
    apiGet<CalendarView>(`/events/calendar?start=${encodeURIComponent(start)}&end=${encodeURIComponent(end)}`),
  /** 手工录入（ADMIN；非 ADMIN 后端 EVT-403） */
  createManual: (body: { title: string; date: string; scope?: string; note?: string }) =>
    apiPost<{ id: string }>('/events', body),
  detail: (id: string) => apiGet<EventDetail>(`/events/${encodeURIComponent(id)}`),
  /** AI 影响分析（幂等复用；LLM 未配置 fail-closed 400/EVT-LLM） */
  analyze: (id: string) => apiPost<AnalyzeResult>(`/events/${encodeURIComponent(id)}/analyze`),
  /** 个股预约披露（东财源，单日；上游慢，调用方放宽 staleTime） */
  earningsByDate: (date: string) =>
    apiGet<EarningsView>(`/events/earnings?date=${encodeURIComponent(date)}`),
}
