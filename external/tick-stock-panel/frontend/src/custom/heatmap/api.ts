// /api/heatmap/* 客户端 — 票 M8-03「板块热力图」扩展页私有（vendor 0 diff：不写入 lib/api.ts）。
//
// 后端为本仓 Java COLA 端点（HeatmapController）：成功响应即 spec 冻结契约的裸 Map
// 形状 { generated_at, degraded, tag, sectors, note }（无 COLA SingleResponse 包装，
// Upstream/Event 端点同款直返）；业务失败（非法 tag HEAT-001）为 HTTP 400 + COLA
// 信封 { success, errCode, errMessage, message, detail }。与上游 FastAPI 直返形状
// 不同，lib/api.ts 的 request 不解包该面，故按 ai-research/api.ts 同构惯例
// （fetch + JSON + 同源 /api 前缀 + 不解 .data 信封 + COLA 失败信封解包）实现本
// 扩展私有薄封装。会话鉴权 = cookie（同源 fetch 默认携带，无需显式 credentials）。
// 查询键前缀 'heatmap' 扩展内自管（lib/queryKeys.ts 为 vendor 核心文件，前缀独立
// 无碰撞）。

export type HeatmapTag = 'concept' | 'industry' | 'region' | 'feature'

export class HeatmapApiError extends Error {
  /** COLA errCode（如 HEAT-001）；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'HeatmapApiError'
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

async function heatmapRequest<T>(path: string, init?: RequestInit): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (typeof init?.body === 'string') headers['Content-Type'] = 'application/json'
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const res = await fetch(path, { ...init, headers })
  let body: (ColaEnvelope & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch { /* 非 JSON 响应体：走下方 HTTP 状态分支 */ }
  const fail = (fallback: string): HeatmapApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new HeatmapApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  // COLA success=false（HTTP 200 携带业务失败）分支
  if (body && body.success === false) throw fail('业务处理失败')
  return body as T
}

// ===== 类型（形状 = HeatmapQryExe 冻结契约投影，snake_case） =====

/** 单板块行 — HeatmapQryExe.SectorView（@JsonProperty 显式映射的冻结键序） */
export interface HeatmapSector {
  name: string
  /** THS 指数代码（如 881101.TI） */
  code: string
  /** 板块温度（MVP 等权 = change_pct） */
  temp: number | null
  change_pct: number | null
  member_count: number | null
  top_gainer: string | null
  top_loser: string | null
}

/** GET /api/heatmap/sectors — spec 冻结契约顶层 */
export interface HeatmapSectors {
  generated_at: string
  degraded: boolean
  tag: HeatmapTag
  sectors: HeatmapSector[]
  note: string | null
}

/** tag 四 tab（顺序即页面 tab 顺序；标签为展示文案） */
export const HEATMAP_TAGS: ReadonlyArray<{ value: HeatmapTag; label: string }> = [
  { value: 'concept', label: '概念' },
  { value: 'industry', label: '行业' },
  { value: 'region', label: '区域' },
  { value: 'feature', label: '特色' },
]

// ===== API surface（HeatmapController 端点） =====

export const heatmapApi = {
  /** 板块热度面（后端 60s TTL 缓存；降级面为 200 + degraded=true + 空 sectors） */
  sectors: (tag: HeatmapTag) =>
    heatmapRequest<HeatmapSectors>(`/api/heatmap/sectors?tag=${tag}`),
}

// ===== 扩展私有查询键（前缀 'heatmap' 独立于 lib/queryKeys.ts 的 QK） =====

export const heatmapQK = {
  /** 整扩展失效根键 */
  root: ['heatmap'] as const,
  sectors: (tag: HeatmapTag) => ['heatmap', 'sectors', tag] as const,
}
