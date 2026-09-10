// /api/heatmap/sectors 板块热度端点（HeatmapController，M8 票05 移动化）。
// 成功响应即 spec 冻结契约的裸 Map { generated_at, degraded, tag, sectors, note }
//（无 COLA SingleResponse 包装）→ client.ts 原样直返；业务失败（非法 tag HEAT-001）
// 为 HTTP 400 + COLA 信封 → ApiError(code)。类型形状 = HeatmapQryExe 冻结投影
//（snake_case），与桌面 heatmap/api.ts 同形。后端 60s TTL 缓存；降级面为
// 200 + degraded=true + 空 sectors + note。
import { apiGet } from './client'

export type HeatmapTag = 'concept' | 'industry' | 'region' | 'feature'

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

export interface HeatmapSectors {
  generated_at: string
  degraded: boolean
  tag: HeatmapTag
  sectors: HeatmapSector[]
  note: string | null
}

/** tag 四 tab（顺序即页面 tab 顺序） */
export const HEATMAP_TAGS: ReadonlyArray<{ value: HeatmapTag; label: string }> = [
  { value: 'concept', label: '概念' },
  { value: 'industry', label: '行业' },
  { value: 'region', label: '区域' },
  { value: 'feature', label: '特色' },
]

export const heatmapApi = {
  sectors: (tag: HeatmapTag) => apiGet<HeatmapSectors>(`/heatmap/sectors?tag=${tag}`),
}
