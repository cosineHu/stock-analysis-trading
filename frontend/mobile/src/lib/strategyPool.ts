// 策略池快照的纯投影（M113，无 React/网络依赖，node:test 直测）。
//
// 口径纪律：快照里 pool 是「扫描池」（顺序即池顺序），meta 是「库级元数据」
// （含不在池内的已归档记录）。**在池数 = pool.length**（不看 meta.archived——
// 池内条目被归档时会同时移出池，但防御性呈现仍以 pool 为准）；归档数只数
// meta 里 archived=true 的记录。两组数字分开呈现，不合并成「共 N 个」——
// 池数与库存数是两个事实。

export interface PoolSnapshotLike {
  pool?: string[]
  meta?: Record<string, { group?: string | null; archived?: boolean; added_at?: string | null }>
}

export interface PoolRow {
  id: string
  group: string | null
  added_at: string | null
}

export interface PoolSummary {
  /** 扫描池条数（pool.length，顺序保持） */
  inPool: number
  /** 库级已归档记录数（meta 里 archived=true，含不在池内的） */
  archived: number
  /** 池内条目实际用到的分组名（去重；未分组不计） */
  groupsInUse: string[]
  rows: PoolRow[]
}

export function poolSummary(snap: PoolSnapshotLike | null | undefined): PoolSummary {
  const pool = Array.isArray(snap?.pool) ? snap!.pool : []
  const meta = snap?.meta ?? {}
  const rows: PoolRow[] = pool.map(id => ({
    id,
    group: meta[id]?.group ?? null,
    added_at: meta[id]?.added_at ?? null,
  }))
  const archived = Object.values(meta).filter(m => m?.archived === true).length
  const groupsInUse = [...new Set(rows.map(r => r.group).filter((g): g is string => !!g))]
  return { inPool: pool.length, archived, groupsInUse, rows }
}
