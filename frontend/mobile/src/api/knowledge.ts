// /api/knowledge/* 知识库端点（KnowledgeController，§10.9/§10.10 移动化）。
// 裸投影（ADR-0009 workbench 查询面，无 COLA 信封）→ client.ts 原样直返；
// 业务失败（KNOW-403 等）为 HTTP 4xx + COLA 信封 → ApiError(code)。
// 类型形状 = 桌面 custom/knowledge/api.ts 同形（snake_case）。
import { apiGet } from './client'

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

export const KNOWLEDGE_PERIOD_LABEL: Record<KnowledgeEntry['period'], string> = {
  morning: '晨报',
  midday: '午报',
  close: '收盘',
}

export const knowledgeApi = {
  list: (limit = 50) =>
    apiGet<{ items: KnowledgeEntry[]; total: number }>(`/knowledge/entries?limit=${limit}`),
  detail: (id: string) => apiGet<KnowledgeDetail>(`/knowledge/entries/${id}`),
}
