// 策略池只读镜像（M113）：GET /api/strategy-pool 快照（revision/groups/pool/meta，
// 上游 api/strategy_pool.py _snapshot 同键）。池是挖掘候选「晋级」与守护全池
// 扫描的目标域；写面（入池/出池/归档/分组）在桌面，移动端零写入口（M107 纪律）。
import { apiGet } from './client'

export interface StrategyPoolSnapshot {
  revision: number
  groups: { id: string; name: string }[]
  /** 扫描池内策略 id（顺序即池顺序） */
  pool: string[]
  /** 库级元数据：含不在池内的已归档策略记录 */
  meta: Record<string, { group?: string | null; archived?: boolean; archived_at?: string | null; added_at?: string | null }>
}

export const strategyPoolApi = {
  snapshot: () => apiGet<StrategyPoolSnapshot>('/strategy-pool'),
}
