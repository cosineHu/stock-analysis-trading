// 选股今日缓存投影（M68）——ScreenerQueryExe 缓存读面的前端纯函数层
// （无 fetch/DOM 依赖，node:test 直测）。合并/排序/交叉命中归一，
// 空态如实返回空数组（ADR-0003：缺=空态不造）。
import type { ScreenerCachedResult, ScreenerCachedSummary } from '../api/screener'

export interface CacheSummaryEntry {
  strategyKey: string
  /** 当日最新一次运行的命中数 */
  total: number
  /** 当日任何一次运行命中的并集计数（可能 > total） */
  everCount: number
  asOf: string | null
}

/**
 * cached-summary → 展示条目：total 降序、同数按 key 字典序（稳定次序）。
 * results 缺失/空 → []（当日无运行记录如实空态）。
 */
export function summaryEntries(summary: ScreenerCachedSummary | null | undefined): CacheSummaryEntry[] {
  const results = summary?.results ?? {}
  const everCounts = summary?.today_ever_counts ?? {}
  return Object.entries(results)
    .map(([strategyKey, v]) => ({
      strategyKey,
      total: typeof v?.total === 'number' ? v.total : 0,
      everCount: typeof everCounts[strategyKey] === 'number' ? everCounts[strategyKey] : 0,
      asOf: v?.as_of ?? null,
    }))
    .sort((a, b) => (b.total - a.total) || a.strategyKey.localeCompare(b.strategyKey))
}

/** 当日并集 symbol 列表（字典序；缓存面当日无运行 → 空数组）。 */
export function everSymbols(cached: ScreenerCachedResult | null | undefined): string[] {
  const rows = cached?.today_ever_rows
  if (!rows) return []
  return Object.keys(rows).sort()
}

/**
 * 单标的交叉命中：当日该 symbol 还命中了哪些**其他**策略（剔除当前查看的
 * strategyKey；by_symbol 只统计各策略当日最新一次——后端 TSP 同语义）。
 */
export function crossStrategies(
  cached: ScreenerCachedResult | null | undefined,
  strategyKey: string | null,
): Record<string, string[]> {
  const bySymbol = cached?.by_symbol ?? {}
  const out: Record<string, string[]> = {}
  for (const [symbol, ids] of Object.entries(bySymbol)) {
    const others = ids.filter(id => id !== strategyKey)
    if (others.length > 0) out[symbol] = others
  }
  return out
}
