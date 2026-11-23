// 模拟盘回合的纯逻辑面（M110 移动端补「回合统计 + 明细」时的可测部分）。
//
// 后端 /paper/rounds 按成交时序正序追加（PaperLedger.roundTrips 顺序遍历 fills），
// 与桌面 custom/paper 的「最新回合在前」相反——反转必须显式写在这里，而不是
// 在 JSX 里 `[...rows].reverse()` 一次了事（那种写法没人测，也没人记得为什么）。
//
// 红线（ADR-003 零编造）：盈亏比/回撤缺省是 null 而非 0（后端如此，前端不得补零），
// 展示成「—」；真 0 与 null 必须能区分。

export interface PaperRoundLite {
  symbol: string
  open_date: string
  close_date: string
  qty: number
  pnl: number
  pnl_pct: number
  holding_days: number
}

/** 时序正序 → 最新在前（桌面同口径）。不改原数组。 */
export function newestFirst<T>(rows: readonly T[] | null | undefined): T[] {
  return rows == null ? [] : [...rows].reverse()
}

/** 盈亏比展示：null/非有限 → '—'（后端无亏损回合时给 null，不是 0 倍）。 */
export function fmtRatio(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v.toFixed(2)
}

/** 回撤展示：null → '—'；正数冠 '-'（回撤语义向下），0 → '0%'。 */
export function fmtDrawdown(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v > 0 ? `-${v.toFixed(2)}%` : '0%'
}

/** 是否有可展示的回合统计：回合数为 0 时统计条整体不渲染（避免一排 0 冒充数据）。 */
export function hasRoundStats(stats: { rounds?: number } | null | undefined): boolean {
  return (stats?.rounds ?? 0) > 0
}