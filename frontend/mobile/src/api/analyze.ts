// AI 分析流通用读取器（M62）——AiAnalyzeTspController 四条 NDJSON 流共用。
// 解析语义在 lib/analyzeStream.ts 纯函数（node:test 锁）；本文件只做
// fetch + 逐行 yield（M61 recapAnalyzeStream 的泛化，事件族同构）。
import { rawStreamingFetch, readNdjsonStream, streamingResponseFailure } from './client.ts'
import { parseAiAnalyzeEvent } from '../lib/analyzeStream.ts'
import type { AiAnalyzeEvent } from '../lib/analyzeStream.ts'

export async function* aiAnalyzeStream(
  path: string,
  body: Record<string, unknown>,
  signal?: AbortSignal,
): AsyncGenerator<AiAnalyzeEvent> {
  const res = await rawStreamingFetch(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal,
  })
  if (!res.ok) throw await streamingResponseFailure(res, `AI 分析请求失败: ${res.status}`)
  yield* readNdjsonStream(res, parseAiAnalyzeEvent)
}
