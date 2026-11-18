import { apiGet, apiPost } from './client'

// 研究工件 API（M12-P2 票）：VT "research that outlives the chat"——把一次
// 判断连同它当时的依据冻结成版本化快照（append-only，同 subject version
// 自增）。context（phase/state/watch_count/as_of_date）由服务端取当下真实
// 值填充；missing evidence 保持可见（不造「完整」假象）。

/** 证据条（来源徽章的留存形态） */
export interface ArtifactEvidence {
  kind: string
  ref: string
}

/** 快照时刻的环境快照（服务端填充；regime 未算如实 null） */
export interface ArtifactContext {
  phase: string | null
  state: string | null
  watch_count: number | null
  as_of_date: string | null
}

/** 研究工件（不可变快照） */
export interface ResearchArtifact {
  id: string
  subject: string
  title: string
  source: 'research' | 'assistant' | 'daily' | 'manual'
  conclusion: string
  evidence: ArtifactEvidence[]
  missing: string[]
  context: ArtifactContext
  version: number
  created_at: number
}

export interface ArtifactSubjectRow {
  subject: string
  count: number
  latest_version: number
  latest_title: string
  latest_created_at: number
}

export interface ArtifactDraft {
  subject: string
  title: string
  source: ResearchArtifact['source']
  conclusion: string
  evidence: ArtifactEvidence[]
  missing: string[]
}

export const artifactApi = {
  list: () =>
    apiGet<{ subjects: ArtifactSubjectRow[]; total: number }>('/research-artifacts'),
  versions: (subject: string) =>
    apiGet<{ subject: string; versions: ResearchArtifact[]; total: number }>(
      `/research-artifacts/${encodeURIComponent(subject)}`,
    ),
  create: (draft: ArtifactDraft) =>
    apiPost<{ created: ResearchArtifact }>('/research-artifacts', draft),
  /** 全史导出（浏览器直接下载 text/markdown；cookie 同源自动携带） */
  exportUrl: (subject: string) =>
    `/api/research-artifacts/${encodeURIComponent(subject)}/export`,
}
