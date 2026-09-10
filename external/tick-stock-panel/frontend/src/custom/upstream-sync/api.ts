// /api/upstream/* 客户端 — 票 M7-02「上游同步」扩展页私有（vendor 0 diff：不写入 lib/api.ts）。
//
// 后端为本仓 Java COLA 端点族（UpstreamController）：GET /checkpoints 响应为冻结契约
// 直返面形状（.scratch/m7-upstream-sync-center/spec.md，非 COLA SingleResponse 信封，
// 按 ai-research/api.ts 惯例不解包 .data）；POST /refresh 仅强制失效缓存（响应形状
// 未冻结，成功即可达）。业务失败为 HTTP 4xx/401 + COLA 信封 { success, errCode,
// errMessage, message, detail }，与 success=false（HTTP 200 携带业务失败）一并归一为
// UpstreamApiError。会话鉴权 = cookie（同源 fetch 默认携带，无需显式 credentials）。
// 查询键前缀 'upstream-sync' 扩展内自管（lib/queryKeys.ts 为 vendor 核心文件，
// 前缀独立无碰撞）。

export class UpstreamApiError extends Error {
  /** COLA errCode；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'UpstreamApiError'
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

async function upstreamRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (typeof init?.body === 'string') headers['Content-Type'] = 'application/json'
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const res = await fetch(path, { ...init, headers })
  let body: (ColaEnvelope & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch { /* 非 JSON 响应体：走下方 HTTP 状态分支 */ }
  const fail = (fallback: string): UpstreamApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new UpstreamApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  // COLA success=false（HTTP 200 携带业务失败）分支
  if (body && body.success === false) throw fail('业务处理失败')
  return body as T
}

// ===== 类型（逐键 = 冻结契约 GET /api/upstream/checkpoints 投影，snake_case） =====

/** 漂移状态 — upstream-sync 脚本语义：pinned 前缀匹配 head → synced；有 head 不匹配 →
 *  behind；head 取不到（离线/git 超时）→ unknown；agentscope 特例按 latest_tag vs version */
export type UpstreamSyncState = 'synced' | 'behind' | 'unknown'

/** 上游 checkpoint 单行 — upstream-lock.yaml 全部 sidecars + frameworks（6 上游） */
export interface UpstreamSource {
  name: string
  /** 'sidecar' 运行时容器 / 'framework' 构建期依赖 */
  tier: 'sidecar' | 'framework'
  repo: string
  /** lock 基线 commit（agentscope 取 tag_commit） */
  pinned: string
  /** lock 版本号；sidecar 无 version 字段为 null */
  version: string | null
  /** 集成方式标签（如 mcp://… / BOM）；lock 无该字段为空数组 */
  integration: string[]
  /** 同步节奏（lock cadence）；sidecar 无该字段为 null */
  cadence: string | null
  /** ls-remote HEAD（离线/git 超时为 null → state=unknown） */
  upstream_head: string | null
  /** 远端最新 tag（agentscope 特例判定用）；其余上游为 null */
  latest_tag: string | null
  state: UpstreamSyncState
  /** Tier B subtree 落后数（仅 tick-stock-panel 有值） */
  behind_count: number | null
  /** 后端按上游推导的操作建议（如「更新 BOM 后跑 /ai/ping 冒烟」） */
  advice: string | null
}

/** Tier C port-trace 单行 — port-trace.yaml 静态面（条目 + status/milestone；live diff 留独立小票） */
export interface PortTrace {
  java_class: string
  /** 上游仓短名（如 financial-api） */
  repo: string
  /** 移植基线 commit */
  baseline: string
  /** planned / ported / adapted / retired（port-trace.yaml 枚举） */
  status: string
  milestone: string
  /** 上游契约文件/目录摘要 */
  paths: string
  notes: string | null
}

/** GET /api/upstream/checkpoints 响应 — lock/trace 文件缺失或全不可达 → HTTP 200 +
 *  degraded=true + note（Q3 整面优雅降级，不引入错误码） */
export interface CheckpointsResponse {
  generated_at: string
  degraded: boolean
  note: string | null
  sources: UpstreamSource[]
  traces: PortTrace[]
}

// ===== API surface（UpstreamController 端点族） =====

export const upstreamApi = {
  /** checkpoint 面（lock + git 漂移 + port-trace，服务端 in-memory 缓存缺省 600s） */
  checkpoints: () => upstreamRequest<CheckpointsResponse>('/api/upstream/checkpoints'),
  /** 强制失效重建（登录用户）；成功后由调用方 invalidate 查询键重取 */
  refresh: () => upstreamRequest<unknown>('/api/upstream/refresh', { method: 'POST' }),
}

// ===== 扩展私有查询键（前缀 'upstream-sync' 独立于 lib/queryKeys.ts 的 QK） =====

export const upstreamSyncQK = {
  /** 整扩展失效根键（refresh 成功后 invalidate 用） */
  root: ['upstream-sync'] as const,
  checkpoints: ['upstream-sync', 'checkpoints'] as const,
}
