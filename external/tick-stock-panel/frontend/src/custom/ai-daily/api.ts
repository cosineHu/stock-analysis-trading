// /api/ai/reports 客户端 — 票 M5-03「AI 日报」扩展页私有（vendor 0 diff：不写入 lib/api.ts）。
//
// 后端为本仓 Java COLA 端点族（票 M5-03, ReportTspController）：响应为自定义 Map 形状
// （列表 {items,page,size,total} / 详情含 content_html），业务失败为 HTTP 400/401/404 +
// COLA 信封 { success, errCode, errMessage, message, detail }（GlobalExceptionHandler 同形）。
// 与上游 FastAPI 直返形状不同，lib/api.ts 的 request 不解包该面，故按 stock-observe/api.ts
// 惯例（fetch + JSON + 同源 /api 前缀）实现本扩展私有薄封装；查询键前缀 'ai-daily'
// 扩展内自管（lib/queryKeys.ts 为 vendor 核心文件，前缀独立无碰撞）。

export class AiDailyApiError extends Error {
  /** COLA errCode（如 REPORT-NF）；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'AiDailyApiError'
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

async function aiDailyRequest<T>(path: string): Promise<T> {
  const res = await fetch(path, { headers: { Accept: 'application/json' } })
  let body: (ColaEnvelope & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch { /* 非 JSON 响应体：走下方 HTTP 状态分支 */ }
  const fail = (fallback: string): AiDailyApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new AiDailyApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  // COLA success=false（HTTP 200 携带业务失败）分支
  if (body && body.success === false) throw fail('业务处理失败')
  return body as T
}

// ===== 类型（形状 = ReportTspController 投影，snake_case） =====

/** 披露五元组（§10.7）：缺一 fail-closed（null 保留），complete=false 由页面横幅警示 */
export interface ReportProvenance {
  data_coverage: number | null
  confidence: string | null
  generated_at: string | null
  model: string | null
  risk_notice: string | null
  complete: boolean
}

export interface ReportItem {
  id: string
  /** 存储编码 morning/midday/close */
  period: string
  /** 中文标签 盘前/午盘/盘后 */
  period_label: string
  trade_date: string
  title: string | null
  provenance: ReportProvenance
  created_at: string | null
  updated_at: string | null
}

/** 详情 = 列表项 + content_html（Thymeleaf 渲染结果，自家模板输出） */
export interface ReportDetail extends ReportItem {
  content_html: string
}

export interface ReportList {
  items: ReportItem[]
  page: number
  size: number
  total: number
}

function buildQuery(params: Record<string, number | undefined>): string {
  const sp = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) {
    if (v != null) sp.set(k, String(v))
  }
  const qs = sp.toString()
  return qs ? `?${qs}` : ''
}

// ===== API surface（ReportTspController 端点族，只读；写入归票04 调度编排链） =====

export const aiDailyApi = {
  list: (page = 0, size = 20) =>
    aiDailyRequest<ReportList>(`/api/ai/reports${buildQuery({ page, size })}`),
  detail: (id: string) => aiDailyRequest<ReportDetail>(`/api/ai/reports/${id}`),
  /** 决策信号列表 + Beta 统计（候选票 03；TSP 原生 JSON，同 helper 可解） */
  decisionSignals: (limit = 20) =>
    aiDailyRequest<DecisionSignalList>(`/api/decision-signals${buildQuery({ limit })}`),
}

// ===== 决策信号（候选票 03，形状 = DecisionSignalTspController 投影） =====

/** 单视野前向归因值（hit=null = watch 无方向不参与统计） */
export interface DecisionHorizonEval {
  close: number
  ret_pct: number
  hit: boolean | null
}

export interface DecisionSignalItem {
  id: number
  report_id: string
  symbol: string
  trade_date: string
  /** 存储编码 morning/midday/close */
  period: string
  action: 'buy' | 'watch' | 'sell'
  score: number | null
  confidence: 'high' | 'medium' | 'low' | null
  entry_price: number | null
  stop_price: number | null
  target_price_1: number | null
  target_price_2: number | null
  base_close: number | null
  /** pending/partial/done/no_base */
  eval_status: string
  eval_1d: DecisionHorizonEval | null
  eval_3d: DecisionHorizonEval | null
  eval_5d: DecisionHorizonEval | null
  eval_10d: DecisionHorizonEval | null
  /** decision-scale-v1 五档带 key（strong_buy/buy/watch/reduce/sell；夹分后口径） */
  scale: string | null
  /** 护栏前原始评分（夹分审计；无夹分 = score 同值） */
  raw_score: number | null
  /** 已施加护栏说明（矛盾/资金流夹分/止损回填；无护栏 null） */
  guardrail_reason: string | null
  /** 止损占位回填标记（锚定价 -3% 保守档，非模型给出） */
  stop_backfilled: boolean
}

/** Beta(1,1) 后验权重（±20% 夹幅线性映射；watch 零样本 weight=1.0） */
export interface DecisionActionStat {
  action: 'buy' | 'watch' | 'sell'
  hits: number
  misses: number
  sample: number
  posterior_mean: number
  weight: number
}

export interface DecisionSignalList {
  signals: DecisionSignalItem[]
  stats: {
    actions: DecisionActionStat[]
    prior_alpha: number
    prior_beta: number
    weight_floor: number
    weight_ceil: number
  }
}

// ===== 扩展私有查询键（前缀 'ai-daily' 独立于 lib/queryKeys.ts 的 QK） =====

export const aiDailyQK = {
  /** 整扩展失效根键 */
  root: ['ai-daily'] as const,
  list: (page: number, size: number) => ['ai-daily', 'list', page, size] as const,
  detail: (id: string | null) => ['ai-daily', 'detail', id] as const,
  decisionSignals: (limit: number) => ['ai-daily', 'decision-signals', limit] as const,
}
