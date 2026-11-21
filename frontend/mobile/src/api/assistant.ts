// AI 助手移动面 API（mobile-assistant 票）：AssistantTspController 6 端点协议
// 镜像（与桌面 custom/assistant/client.ts 同构——移动为独立代码库，不跨库引用，
// 协议契约为准：NDJSON 逐行事件、sessions camelCase 载荷、未知事件静默忽略）。
import { apiGet, apiPost } from './client'

export interface AssistantStatus {
  configured: boolean
  provider: string
  model: string
  supports_tools: boolean
}

export interface QuickSuggest {
  id: string
  label: string
  prompt: string
  group?: string
}

export interface AssistantEvent {
  type: 'notice' | 'tool_call' | 'tool_result' | 'action_confirm' | 'rounds_confirm'
    | 'delta' | 'assistant_context' | 'error' | 'done' | 'ping'
  message?: string
  call_id?: string
  name?: string
  args?: Record<string, unknown>
  ok?: boolean
  summary?: string
  elapsed_ms?: number
  label?: string
  risk?: string
  expires_in?: number
  reached?: number
  content?: string
  reasoning_content?: string
  reasoning_context?: string
  kind?: string
  hint?: string
  /** M56：工具结果附图（daily_kline / intraday payload，见 lib/assistantCharts）。 */
  charts?: AssistantChartPayload[]
}

/** 后端 tool_result.charts 项（api-contract M56 契约，与 lib/assistantCharts 同形）。 */
export interface AssistantChartPayload {
  kind: 'daily_kline' | 'intraday'
  symbol: string
  name?: string
  points: (string | number | null)[][]
  prev_close?: number
}

export interface AssistantHistoryMessage {
  role: 'user' | 'assistant'
  content: string
}

/** 服务端会话载荷（camelCase 契约——PUT 必须带 activeId，否则静默丢活跃会话） */
export interface AssistantSession {
  id: string
  title: string
  createdAt: number
  messages: AssistantHistoryMessage[]
}

export function assistantStatus(): Promise<AssistantStatus> {
  return apiGet<AssistantStatus>('/api/custom/assistant/status')
}

export function assistantSuggests(): Promise<QuickSuggest[]> {
  return apiGet<{ suggests: QuickSuggest[] }>('/api/custom/assistant/suggests').then(b => b.suggests)
}

export function assistantSessions(): Promise<{ sessions: AssistantSession[]; activeId: string }> {
  return apiGet<{ sessions: AssistantSession[]; activeId: string }>('/api/custom/assistant/sessions')
}

/** 防抖略过（移动低频直写）；静默降级——同步失败不阻塞本地会话 */
export async function putAssistantSessions(sessions: AssistantSession[], activeId: string): Promise<void> {
  try {
    await apiPost('/api/custom/assistant/sessions', { sessions, activeId })
  } catch { /* 服务端合并面不可用不阻塞本地 */ }
}

export async function decideAssistantAction(callId: string, approve: boolean): Promise<void> {
  await apiPost(`/api/custom/assistant/actions/${encodeURIComponent(callId)}/decision`, { approve })
}

/**
 * 对话主入口：POST NDJSON 逐行 yield 事件；signal 支持中断。
 * 协议 = 桌面同构：逐行 JSON.parse，未知行静默忽略（ping 心跳等）。
 */
export async function* assistantChatStream(
  body: { messages: AssistantHistoryMessage[] },
  signal?: AbortSignal,
): AsyncGenerator<AssistantEvent> {
  const res = await fetch('/api/custom/assistant/chat', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal,
  })
  if (!res.ok) {
    let detail = ''
    try {
      const parsed = JSON.parse(await res.text()) as { detail?: string; message?: string }
      detail = parsed.detail ?? parsed.message ?? ''
    } catch { /* 忽略解析失败走状态码文案 */ }
    throw new Error(detail || `AI 助手请求失败: ${res.status}`)
  }
  if (!res.body) throw new Error('响应无 body')
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buf = ''
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    buf += decoder.decode(value, { stream: true })
    const lines = buf.split('\n')
    buf = lines.pop() ?? ''
    for (const line of lines) {
      const ev = parseEventLine(line)
      if (ev) yield ev
    }
  }
  const tail = parseEventLine(buf)
  if (tail) yield tail
}

function parseEventLine(line: string): AssistantEvent | null {
  const text = line.trim()
  if (!text) return null
  try {
    return JSON.parse(text) as AssistantEvent
  } catch {
    return null
  }
}
