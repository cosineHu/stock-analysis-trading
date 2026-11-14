// /api/ai/research/* 客户端 — 票 M6-05「研究 Agent」扩展页私有（vendor 0 diff：不写入 lib/api.ts）。
//
// 后端为本仓 Java COLA 端点族（票 M6-04, ResearchTspController）：成功响应为自定义 Map
// 形状（创建/续轮 {id,key_source,turn} / 列表 {items,total} / 详情 {session,messages}），
// 业务失败为 HTTP 4xx + COLA 信封 { success, errCode, errMessage, message, detail }
//（errCode ∈ AGENT-001/AGENT-NF/AGENT-STATE/AGENT-LLM）。与上游 FastAPI 直返形状不同，
// lib/api.ts 的 request 不解包该面，故按 ai-daily/api.ts 惯例（fetch + JSON + 同源 /api
// 前缀 + 不解 .data 信封）实现本扩展私有薄封装；POST 端点按 stock-observe/api.ts 惯例
// 透传 RequestInit。会话鉴权 = cookie（同源 fetch 默认携带，无需显式 credentials）。
// SSE 事件流（/sessions/{id}/events）用原生 EventSource 消费（cookie 同源自动携带），
// 解析逻辑见 AiResearchPage.tsx。查询键前缀 'ai-research' 扩展内自管
//（lib/queryKeys.ts 为 vendor 核心文件，前缀独立无碰撞）。

export class AiResearchApiError extends Error {
  /** COLA errCode（如 AGENT-NF / AGENT-STATE）；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'AiResearchApiError'
    this.code = code
  }
}

interface ColaEnvelope {
  success?: boolean
  errCode?: string
  errMessage?: string
  /** GlobalExceptionHandler 兼容附加（TSP 前端读 detail/message 渲染） */
  message?: string
  detail?: string
}

async function aiResearchRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (typeof init?.body === 'string') headers['Content-Type'] = 'application/json'
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const res = await fetch(path, { ...init, headers })
  let body: (ColaEnvelope & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch { /* 非 JSON 响应体：走下方 HTTP 状态分支 */ }
  const fail = (fallback: string): AiResearchApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new AiResearchApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  // COLA success=false（HTTP 200 携带业务失败）分支
  if (body && body.success === false) throw fail('业务处理失败')
  return body as T
}

// ===== 类型（形状 = ResearchTspController 投影，snake_case） =====

/** 发起产物 — ResearchSessionExe.SessionStarted 投影（HTTP 200 即该轮已异步发起） */
export interface SessionStarted {
  id: string
  /** fuyao 密钥来源：'system'=系统通道（页头徽标）；'user'/null 不显示徽标 */
  key_source: string | null
  /** 投研角色（票 M8-04）：恒为归一后合法 id（neutral|value|momentum|risk|industry|macro） */
  role_id: string | null
  turn: number
}

export interface ResearchSessionItem {
  id: string
  title: string | null
  key_source: string | null
  /** 投研角色（票 M8-04）：null = neutral（历史行） */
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
}

// ===== API surface（ResearchTspController 端点族） =====

export const aiResearchApi = {
  /**
   * 创建会话并发起第一轮：{message, title?, role_id?} → {id, key_source, role_id, turn}
   * （票 M8-04：roleId 随 create 发送，缺省 undefined 时后端落 neutral；未知 id 400 AGENT-001）
   */
  createSession: (message: string, title?: string, roleId?: string) => {
    const payload: { message: string; title?: string; role_id?: string } = { message }
    if (title) payload.title = title
    if (roleId) payload.role_id = roleId
    return aiResearchRequest<SessionStarted>('/api/ai/research/sessions', {
      method: 'POST',
      body: JSON.stringify(payload),
    })
  },
  /** 续轮：{message} → {id, key_source, role_id, turn}（角色随会话，续轮不重选） */
  continueSession: (id: string, message: string) =>
    aiResearchRequest<SessionStarted>(`/api/ai/research/sessions/${id}/messages`, {
      method: 'POST',
      body: JSON.stringify({ message }),
    }),
  /**
   * HITL 确认回传（checkpoint §十九）：{reply_id, approve} → {ok, id, role_id, turn}。
   * 新轮事件沿同一 SSE 缓冲追加——决策成功后以返回的 turn 重开事件流。
   * 未知/过期 reply_id 或运行时缺席 → 404 AGENT-NF；并发轮次 → 400 AGENT-STATE。
   */
  confirmDecision: (id: string, replyId: string, approve: boolean) =>
    aiResearchRequest<SessionStarted & { ok: boolean }>(
      `/api/ai/research/sessions/${id}/confirm`,
      {
        method: 'POST',
        body: JSON.stringify({ reply_id: replyId, approve }),
      },
    ),
  list: (limit = 20) =>
    aiResearchRequest<ResearchSessionList>(`/api/ai/research/sessions?limit=${limit}`),
  detail: (id: string) =>
    aiResearchRequest<ResearchSessionDetail>(`/api/ai/research/sessions/${id}`),
}

// ===== 扩展私有查询键（前缀 'ai-research' 独立于 lib/queryKeys.ts 的 QK） =====

export const aiResearchQK = {
  /** 整扩展失效根键（发起轮次成功后 invalidate，刷新会话列表排序/标题） */
  root: ['ai-research'] as const,
  list: (limit: number) => ['ai-research', 'list', limit] as const,
  detail: (id: string | null) => ['ai-research', 'detail', id] as const,
}
