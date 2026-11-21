// AI 分析流事件（M61/M62 移动端消费面）——AiAnalyzeTspController 四条 NDJSON 流
// （market-recap / stock-analysis / financials / rps rotation-analyze）共用事件族
// meta/delta/error/done/ping（AiAnalyzeEvents 工厂镜像）。纯函数（无 fetch/DOM
// 依赖，node:test 直测）；流读取器在 api/analyze.ts。

/** meta 事件（四条流的键并集；各流缺键省略，levels 对象不透传——UI 用不上）。 */
export interface AiAnalyzeMeta {
  type: 'meta'
  as_of?: string
  symbol?: string
  days?: number
  periods?: number
  close?: number
  emotion_score?: number
  emotion_label?: string
  summary?: string
}

export type AiAnalyzeEvent =
  | AiAnalyzeMeta
  | { type: 'delta'; content: string }
  | { type: 'error'; message: string }
  | { type: 'done' }
  | { type: 'ping' }

/**
 * 逐行解析 NDJSON 事件：空行/非法 JSON/未知 type → null（静默忽略——ping
 * 心跳与潜在新增事件类型不炸消费端，协议注释同款口径）。delta 缺 content、
 * error 缺 message 视为非法 → null（不造空事件）。
 */
export function parseAiAnalyzeEvent(line: string): AiAnalyzeEvent | null {
  const trimmed = line.trim()
  if (!trimmed) return null
  let raw: Record<string, unknown>
  try {
    raw = JSON.parse(trimmed) as Record<string, unknown>
  } catch {
    return null
  }
  const type = raw.type
  if (type === 'delta' && typeof raw.content === 'string' && raw.content.length > 0) {
    return { type: 'delta', content: raw.content }
  }
  if (type === 'error' && typeof raw.message === 'string' && raw.message.length > 0) {
    return { type: 'error', message: raw.message }
  }
  if (type === 'done') return { type: 'done' }
  if (type === 'ping') return { type: 'ping' }
  if (type === 'meta') {
    const meta: AiAnalyzeMeta = { type: 'meta' }
    if (typeof raw.as_of === 'string') meta.as_of = raw.as_of
    if (typeof raw.symbol === 'string') meta.symbol = raw.symbol
    if (typeof raw.days === 'number' && Number.isFinite(raw.days)) meta.days = raw.days
    if (typeof raw.periods === 'number' && Number.isFinite(raw.periods)) meta.periods = raw.periods
    if (typeof raw.close === 'number' && Number.isFinite(raw.close)) meta.close = raw.close
    if (typeof raw.emotion_score === 'number' && Number.isFinite(raw.emotion_score)) {
      meta.emotion_score = raw.emotion_score
    }
    if (typeof raw.emotion_label === 'string') meta.emotion_label = raw.emotion_label
    if (typeof raw.summary === 'string') meta.summary = raw.summary
    return meta
  }
  return null
}
