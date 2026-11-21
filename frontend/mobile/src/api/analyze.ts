// AI 分析流通用读取器（M62）——AiAnalyzeTspController 四条 NDJSON 流共用。
// 解析语义在 lib/analyzeStream.ts 纯函数（node:test 锁）；本文件只做
// fetch + 逐行 yield（M61 recapAnalyzeStream 的泛化，事件族同构）。
import { parseAiAnalyzeEvent } from '../lib/analyzeStream'
import type { AiAnalyzeEvent } from '../lib/analyzeStream'

export async function* aiAnalyzeStream(
  path: string,
  body: Record<string, unknown>,
  signal?: AbortSignal,
): AsyncGenerator<AiAnalyzeEvent> {
  const res = await fetch(path, {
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
    throw new Error(detail || `AI 分析请求失败: ${res.status}`)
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
      const ev = parseAiAnalyzeEvent(line)
      if (ev) yield ev
    }
  }
  if (buf.trim()) {
    const ev = parseAiAnalyzeEvent(buf)
    if (ev) yield ev
  }
}
