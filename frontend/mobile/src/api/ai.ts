// /api/ai/* 客户端（票 04）—— AI 日报 + 研究 Agent + 事件影响分析三族端点的类型与调用。
//
// 形状 = 桌面端同功能先例（逐功能对照）：
//  - external/tick-stock-panel/frontend/src/custom/ai-daily/api.ts   → /api/ai/reports*
//  - external/tick-stock-panel/frontend/src/custom/ai-research/api.ts → /api/ai/research/sessions*
//  - EventController#analyze（/api/events/{id}/analyze）               → 事件影响 AI 分析
//
// 移动端差异：桌面因 vendor 0-diff 各自私有 fetch 封装；移动端骨架（票 01）已有同构薄封装
// client.ts（COLA 信封解包 + success=false 抛 ApiError + 401 统一跳登录 + 同源 /api 前缀 +
// cookie 鉴权），本模块只叠类型与端点路径，不重复实现传输层。
// 注意：AI 端点成功响应为自定义 Map 投影（无 success 字段），client.ts 原样透传，符合契约。
//
// SSE 事件流（GET /api/ai/research/sessions/{id}/events，text/event-stream）不用 fetch 封装：
// 页面以原生 EventSource 消费（cookie 同源自动携带；断线自动重连带 Last-Event-ID 回放），
// 事件名/载荷与解析语义见 pages/ResearchPage.tsx（对齐桌面 AiResearchPage.tsx）。

import { apiGet, apiPost } from './client'

// ===== AI 日报（/api/ai/reports*，ReportTspController 投影，snake_case） =====

/** 披露五元组（§10.7）：缺一 fail-closed（null 保留），complete=false 由页面横幅警示 */
export interface ReportProvenance {
  data_coverage: number | null
  confidence: string | null
  generated_at: string | null
  model: string | null
  risk_notice: string | null
  complete: boolean
}

export interface ReportItem {
  id: string
  /** 存储编码 morning/midday/close */
  period: string
  /** 中文标签 盘前/午盘/盘后 */
  period_label: string
  trade_date: string
  title: string | null
  provenance: ReportProvenance
  created_at: string | null
  updated_at: string | null
}

/** 详情 = 列表项 + content_html（后端 Thymeleaf 渲染产物，自家模板输出） */
export interface ReportDetail extends ReportItem {
  content_html: string
}

export interface ReportList {
  items: ReportItem[]
  page: number
  size: number
  total: number
}

// ===== 研究 Agent（/api/ai/research/sessions*，ResearchTspController 投影） =====

/** 发起产物 — 该轮已异步发起；随后以 EventSource 消费 /sessions/{id}/events 取增量 */
export interface SessionStarted {
  id: string
  /** 'system'=系统密钥通道；'user'/null=用户通道 */
  key_source: string | null
  /** 投研角色，恒为归一后合法 id（neutral|value|momentum|risk|industry|macro） */
  role_id: string | null
  turn: number
}

export interface ResearchSessionItem {
  id: string
  title: string | null
  key_source: string | null
  /** null = neutral（历史行） */
  role_id: string | null
  created_at: string
  updated_at: string
}

export interface ResearchSessionList {
  items: ResearchSessionItem[]
  total: number
}

/** 工具调用轨迹（agent_messages.tool_calls jsonb 行）— args 为原始参数 JSON 文本（2000 字符截断护栏） */
export interface ToolCallRecord {
  id: string
  name: string
  args?: string | null
  state?: string | null
}

export interface HistoryMessage {
  id: number
  turn: number
  role: 'user' | 'assistant'
  content: string | null
  tool_calls: ToolCallRecord[] | null
  prompt_tokens: number | null
  completion_tokens: number | null
  total_tokens: number | null
  created_at: string
}

export interface ResearchSessionDetail {
  session: ResearchSessionItem
  messages: HistoryMessage[]
  /**
   * 挂起确认（HITL 决策入口恢复）：confirm_required 是 SSE 事件不落库，刷新后
   * 靠这里如实重建决策横幅；无挂起/运行时缺席（重启/TTL 过期）/已裁决 → null
   */
  pending_confirm: {
    reply_id: string
    tool_calls: Array<{ id: string; name: string; args?: string | null }>
  } | null
}

// ===== 事件影响分析（POST /api/events/{id}/analyze，EventController#analyze 投影） =====

/** verdict/provenance 为原始 JSON 字符串（后端 rawJson 直传，由调用方按需解析） */
export interface EventAnalyzeResult {
  /** true = 幂等复用已有分析（未重新调用 LLM） */
  reused: boolean
  analysis: { verdict: string; provenance: string } | null
  /** LLM 输出未过校验时的降级标记 */
  verdict_degraded: boolean
}

// ===== 调用面 =====

export const aiApi = {
  // ── AI 日报（只读；生成归调度编排链） ──
  reports: (page = 0, size = 20) => {
    const qs = new URLSearchParams({ page: String(page), size: String(size) })
    return apiGet<ReportList>(`/api/ai/reports?${qs}`)
  },
  report: (id: string) => apiGet<ReportDetail>(`/api/ai/reports/${id}`),

  // ── 研究 Agent ──
  /** 创建会话并发起第一轮：{message,title?,role_id?} → {id,key_source,role_id,turn}（HTTP 200 即已异步发起） */
  createSession: (message: string, title?: string, roleId?: string) => {
    const payload: { message: string; title?: string; role_id?: string } = { message }
    if (title) payload.title = title
    if (roleId) payload.role_id = roleId
    return apiPost<SessionStarted>('/api/ai/research/sessions', payload)
  },
  /** 续轮：{message} → 同上（角色随会话固定，续轮不带 role_id） */
  continueSession: (id: string, message: string) =>
    apiPost<SessionStarted>(`/api/ai/research/sessions/${id}/messages`, { message }),
  /**
   * HITL 确认回传（checkpoint §十九）：{reply_id, approve} → 续轮发起
   * {ok,id,role_id,turn}。后端把挂起的 ToolUseBlock 随决策重放进历史——已批准
   * 的调用执行、未批准的拒绝，新轮事件沿同一 SSE 缓冲追加（**须以返回 turn
   * 重开流**）。未知会话/运行时缺席/replyId 不匹配 → 404；并发轮次 → 400。
   */
  confirmAction: (id: string, replyId: string, approve: boolean) =>
    apiPost<{ ok: boolean; id: string; role_id: string | null; turn: number }>(
      `/api/ai/research/sessions/${id}/confirm`, { reply_id: replyId, approve }),
  sessions: (limit = 20) => apiGet<ResearchSessionList>(`/api/ai/research/sessions?limit=${limit}`),
  session: (id: string) => apiGet<ResearchSessionDetail>(`/api/ai/research/sessions/${id}`),

  // ── 事件影响分析（幂等；LLM 未配置 fail-closed 400） ──
  analyzeEvent: (id: string) => apiPost<EventAnalyzeResult>(`/api/events/${id}/analyze`),
}

// ===== 查询键（react-query；前缀 'ai' 移动端独占） =====

export const aiQK = {
  root: ['ai'] as const,
  reports: (page: number, size: number) => ['ai', 'reports', page, size] as const,
  report: (id: string | null) => ['ai', 'report', id] as const,
  sessions: (limit: number) => ['ai', 'sessions', limit] as const,
  session: (id: string | null) => ['ai', 'session', id] as const,
}
