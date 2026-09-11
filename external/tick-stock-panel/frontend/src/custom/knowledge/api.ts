// 知识库 API（§10.9 雏形）：/api/knowledge/* 裸投影（ADR-0009 workbench 查询面）。
export class KnowledgeApiError extends Error {
  readonly code: string
  constructor(message: string, code = '') {
    super(message)
    this.name = 'KnowledgeApiError'
    this.code = code
  }
}

export interface KnowledgeConclusion {
  win_rate?: number
  cumulative_return?: number
  benchmark?: string
  summary?: string
  written_at?: string
  [key: string]: unknown
}

export interface KnowledgeEntry {
  id: string
  period: 'morning' | 'midday' | 'close'
  trade_date: string
  title: string | null
  has_conclusion: boolean
  conclusion: KnowledgeConclusion | null
}

export interface KnowledgeDetail {
  entry: KnowledgeEntry
  content_html: string
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(path, { credentials: 'same-origin', ...init })
  let body: (Record<string, unknown> & { errCode?: string; errMessage?: string }) | null = null
  try {
    body = await res.json()
  } catch {
    /* 非 JSON：走状态分支 */
  }
  if (!res.ok) {
    const msg =
      ([body?.errMessage, body?.detail].find(v => typeof v === 'string' && v) as string) ??
      `${res.status} ${res.statusText}`
    throw new KnowledgeApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  return body as T
}

export const knowledgeApi = {
  list: (limit = 100) =>
    request<{ items: KnowledgeEntry[]; total: number }>(
      `/api/knowledge/entries?limit=${limit}`,
    ),
  detail: (id: string) => request<KnowledgeDetail>(`/api/knowledge/entries/${id}`),
  putConclusion: (
    id: string,
    input: { win_rate: number; cumulative_return: number; benchmark: string; summary?: string },
  ) =>
    request<{ ok: boolean; entry: KnowledgeEntry }>(
      `/api/knowledge/entries/${id}/conclusion`,
      { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(input) },
    ),
}

export const knowledgeQK = {
  list: (limit: number) => ['knowledge', 'list', limit] as const,
  detail: (id: string) => ['knowledge', 'detail', id] as const,
}
