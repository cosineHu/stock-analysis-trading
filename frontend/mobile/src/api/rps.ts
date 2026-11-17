// RPS 板块轮动 API（mobile-rps 票）：GET /api/rps/rotation 只读镜像
// （桌面 RPS 轮动视图）。形状特殊性：不是行列表而是**矩阵**——
//   dates: ["2026-09-16", ...] 降序（[0] = 最新交易日）
//   columns: { "2026-09-16": [{name, pct}, ...] }  每日一列，已按 pct 降序
//   pct 是**当日涨跌幅比例**（0.045 = +4.5%），非累计。
// 参数：days ∈ 7..30（越界后端 400 RPS-002）、kind concept|industry、
// level（仅 industry 有效，层级过滤）。
// 移动面：显示最新日强度榜 + 可选 N 日累计（对同板块跨日期 pct 求和的近似
// 「轮动动能」——口径在 UI 明示为「N日累计涨跌（逐日和）」，不冒充 RPS 值）。
import { apiGet } from './client'

export interface RpsItem {
  name: string
  /** 当日涨跌幅（比例，0.045 = +4.5%） */
  pct: number
}

export interface RpsRotation {
  /** 降序日期；[0] 为最新交易日 */
  dates: string[]
  /** 日期 → 当日板块列表（已降序） */
  columns: Record<string, RpsItem[]>
  concept_count: number
}

export type RpsKind = 'concept' | 'industry'

export const rpsApi = {
  rotation: (opts?: { days?: number; kind?: RpsKind; level?: number }) => {
    const p = new URLSearchParams()
    if (opts?.days != null) p.set('days', String(opts.days))
    if (opts?.kind) p.set('kind', opts.kind)
    if (opts?.level != null) p.set('level', String(opts.level))
    const qs = p.toString()
    return apiGet<RpsRotation>(`/rps/rotation${qs ? `?${qs}` : ''}`)
  },
}
