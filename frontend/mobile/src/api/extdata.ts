// 概念/行业扩展数据 API（mobile-capabilities 票）：ExtDataTspController 契约。
// 配置列表 → 维度行（columns 投影轻量拉取，客户端拆标签计数）→ 成分股
// （dimension-members 服务端边界匹配 + instruments 真名 enrich）。
import { apiGet, apiPost } from './client'
import { extColumnName } from '../lib/extColumns'

export { extColumnName }

export interface ExtField {
  name: string
  dtype: string
  label: string
}

export interface ExtConfig {
  id: string
  label: string
  mode: 'snapshot' | 'timeseries'
  fields: ExtField[]
  description?: string
  latest_sync_date: string | null
  row_count?: number | null
}

export type ExtRow = Record<string, string | null>

/**
 * 时序表可评估列选项（选股条件构建器「扩展列」组）：仅时序表声明字段——
 * snapshot 表不进评估面（回看即未来函数，后端反查同口径）；symbol/code 键列
 * 不作条件字段。表拉取失败 → 抛给调用方（构建器侧静默空组，主路径不阻断）。
 */
export async function evaluationColumnOptions(): Promise<
  { field: string; label: string }[]
> {
  const { items } = await extDataApi.configs()
  return items
    .filter(c => c.mode === 'timeseries')
    .flatMap(c =>
      c.fields
        .filter(f => f.name && f.name !== 'symbol' && f.name !== 'code')
        .map(f => ({ field: extColumnName(c.id, f.name), label: `${c.label}·${f.name}` })),
    )
}

export const extDataApi = {
  configs: () => apiGet<{ items: ExtConfig[] }>('/ext-data'),

  /** 明细行；columns 传维度字段名可把载荷缩到单列。 */
  rows: (configId: string, opts?: { columns?: string; limit?: number }) => {
    const qs = new URLSearchParams()
    if (opts?.columns) qs.set('columns', opts.columns)
    qs.set('limit', String(opts?.limit ?? 20000))
    return apiGet<{ id: string; date: string | null; total: number; limit: number; rows: ExtRow[] }>(
      `/ext-data/${encodeURIComponent(configId)}/rows?${qs}`,
    )
  },

  /** 成分股：field=维度字段 value=标签值（服务端正则边界完整匹配）。 */
  dimensionMembers: (configId: string, field: string, value: string) => {
    const qs = new URLSearchParams({ field, value })
    return apiGet<{
      id: string
      date: string | null
      field: string
      value: string
      total: number
      limit: number
      rows: ExtRow[]
    }>(`/ext-data/${encodeURIComponent(configId)}/dimension-members?${qs}`)
  },

  /** 手动触发预设拉取（30s+ 阻塞，成功后需失效重查）。 */
  fetchPreset: (configId: string) =>
    apiPost<{ status: string; rows?: number }>(`/ext-data/presets/${encodeURIComponent(configId)}/fetch`),
}
