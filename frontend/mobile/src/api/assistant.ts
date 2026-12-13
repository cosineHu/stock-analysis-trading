// AI 助手移动面 API（mobile-assistant 票）：AssistantTspController 6 端点协议
// 镜像（与桌面 custom/assistant/client.ts 同构——移动为独立代码库，不跨库引用，
// 协议契约为准：NDJSON 逐行事件、sessions camelCase 载荷、未知事件静默忽略）。
import { apiGet, apiPost, apiPut, rawStreamingFetch, readNdjsonStream, streamingResponseFailure } from './client.ts'
import { createSerializedSync, mergeForSync, pickActiveId } from '../lib/assistantSessions.ts'
import { getApiBase, getSessionGeneration, isNative } from './native.ts'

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
    // 必须是 PUT：后端 @PutMapping("/sessions")，POST 命中 405。
    // 历史缺陷：此处曾用 apiPost + catch 静默 → 会话从未真正同步到服务端
    // （换设备看不到，且本地看起来一切正常）。
    await apiPut('/api/custom/assistant/sessions', { sessions, activeId })
  } catch { /* 服务端合并面不可用不阻塞本地 */ }
}

/**
 * 先读远端、合并、再整体写回。
 *
 * <p><b>为什么不能直接 PUT</b>：后端 `save` 是整体覆盖（`REPLACE_EXISTING`），
 * 传什么就存什么。移动端只持有自己这一条会话，直接 PUT 会把服务端上**其他
 * 设备写的会话全删掉**。桌面 vendor 用 `sessionsMerge.ts` 处理同一件事，
 * 移动端在 `lib/assistantSessions.ts` 里有等价实现。
 *
 * <p>读失败（离线/未登录）必须 fail-closed：远端未知时不能整体覆盖。
 * 本地持久化由页面负责，下次更新或重新进入页面时再尝试同步。
 */
async function syncAssistantSessionsOnce(
  localSessions: AssistantSession[],
  localActiveId: string,
  isCurrent: () => boolean,
): Promise<void> {
  if (!isCurrent()) return
  let remoteSessions: AssistantSession[] = []
  let remoteActiveId = ''
  try {
    const remote = await assistantSessions()
    remoteSessions = remote.sessions
    remoteActiveId = remote.activeId
  } catch { return /* 远端未知：禁止整体 PUT，保留本地等待下次同步 */ }
  if (!Array.isArray(remoteSessions)) return

  const merged = mergeForSync(remoteSessions, localSessions)
  const activeId = pickActiveId(merged, localActiveId, remoteActiveId)
  // 不能只依赖 request 内检查：GET 与 PUT 是两个独立请求，且可能在队列里跨登录。
  if (!isCurrent()) return
  await putAssistantSessions(merged, activeId)
}

/** 入队捕获 scope，执行及 PUT 前复核；同会话 refresh 不改变 generation。 */
function assistantSyncScope(): string {
  const native = isNative()
  return JSON.stringify([getSessionGeneration(), native, native ? getApiBase() : ''])
}

/** 同一 JS 上下文内共用队列：页面重挂载也不会让旧 PUT 晚于新 PUT。 */
export const syncAssistantSessions = createSerializedSync(syncAssistantSessionsOnce, assistantSyncScope)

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
  const res = await rawStreamingFetch('/api/custom/assistant/chat', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal,
  })
  if (!res.ok) throw await streamingResponseFailure(res, `AI 助手请求失败: ${res.status}`)
  yield* readNdjsonStream(res, parseEventLine)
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
