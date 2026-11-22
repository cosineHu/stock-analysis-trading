// 选股 API（mobile-screener 票）：ScreenerTspController 端点协议镜像
// （桌面选股页的轻量移动形态）：
//  - GET /api/screener/strategies → { presets }：25 个预设策略（含内置/自定义）；
//  - POST /api/screener/run_preset → ScreenerResult（as_of/strategy/rows/total/
//    elapsed_ms），用默认参数跑注册策略；
//  - POST /api/screener/run（M46）→ 自定义条件选股（DSL：字段+比较符+阈值，
//    多条件 AND；conditions 空 → 0 行 fail-closed）。
// 契约注意：PresetCmd.pool 是 List<String> 而非字符串（传字符串会 400），
// 不传即全市场；结果行 name 可能 null（instruments 面缺名）——UI 如实用代码，
// change_pct/vol_ratio_5d 等均为比例（×100 展示）——DSL 阈值同口径（涨幅 5%
// 须填 0.05），UI 负责换算提示。
import { apiGet, apiPost } from './client'

export interface ScreenerPreset {
  id: string
  name: string
  description: string
  tags: string[]
  source: string
  asset_types: string[]
  timeframes: string[]
  version: string
}

export interface ScreenerRow {
  symbol: string
  date: string
  name: string | null
  close: number
  change_pct: number | null
  volume: number
  amount: number
  turnover_rate: number | null
  vol_ratio_5d: number | null
  consecutive_limit_ups: number
  rsi_14: number | null
  macd_hist: number | null
  [k: string]: unknown   // 其余 ~40 个指标列原样保留（详情按需扩展）
}

export interface ScreenerResult {
  as_of: string | null
  strategy: string
  rows: ScreenerRow[]
  total: number
  elapsed_ms: number
}

// ── M68 今日缓存面（ScreenerQueryExe 读投影镜像）：每次成功 run（含移动端
// run_preset/run）都落 screener_runs 快照（DB 是事实源），缓存面读回按用户
// 隔离——选股页「执行记录/秒开结果」形态（投资科学同思路），零后端改动。 */

/** GET /cached-summary：results[today最新] + today_ever_counts[today并集计数]。 */
export interface ScreenerCachedSummary {
  as_of: string | null
  results: Record<string, { total: number; as_of: string | null }>
  today_ever_counts: Record<string, number>
  updated_at: string | null
}

/** GET /cached-result/{strategyId}：result=最新快照（null=当日无运行），
 *  today_ever_rows=当日任何一次运行命中的并集（symbol → 行），by_symbol=
 *  symbol → 命中的策略列表（只统计各策略最新一次）。 */
export interface ScreenerCachedResult {
  result: ScreenerResult | null
  today_ever_rows: Record<string, ScreenerRow> | null
  by_symbol: Record<string, string[]>
}

export const screenerApi = {
  strategies: () => apiGet<{ presets: ScreenerPreset[] }>('/screener/strategies'),
  runPreset: (strategyId: string, assetType?: string) =>
    apiPost<ScreenerResult>('/screener/run_preset', {
      strategy_id: strategyId,
      ...(assetType ? { asset_type: assetType } : {}),
    }),
  /** 自定义条件选股（M46）：conditions 每条「field op 阈值」三元式，AND 合并；
   *  空数组 → 0 行（fail-closed，不评估不落快照）。阈值口径：change_pct 0.05
   *  = +5%（比例非百分数），consecutive_limit_ups 等计数按原值。 */
  runConditions: (conditions: string[], opts?: { orderBy?: string; limit?: number; assetType?: string }) =>
    apiPost<ScreenerResult>('/screener/run', {
      conditions,
      ...(opts?.orderBy ? { order_by: opts.orderBy } : {}),
      ...(opts?.limit ? { limit: opts.limit } : {}),
      ...(opts?.assetType && opts.assetType !== 'all' ? { asset_type: opts.assetType } : {}),
    }),
  // M16-P3 命中回灌统计（DSA 吸收件1 的红线安全形态：只统计不校准）
  hitStats: (strategyId?: string) =>
    apiGet<HitStatsResponse>(
      `/screener/hit-stats${strategyId ? `?strategy_id=${encodeURIComponent(strategyId)}` : ''}`,
    ),
  settleHitStats: () =>
    apiPost<{ seeded: number; settled: number }>('/screener/hit-stats/settle', {}),
  // M68 今日缓存读面（只读快照，不触发运行）
  cachedSummary: () => apiGet<ScreenerCachedSummary>('/screener/cached-summary'),
  cachedResult: (strategyId: string) =>
    apiGet<ScreenerCachedResult>(
      `/screener/cached-result/${encodeURIComponent(strategyId)}`,
    ),
}

/** 命中统计行：n 如实（样本不足时前端直说，不修饰）。 */
export interface HitStatRow {
  strategy_key: string
  horizon: number
  n: number
  hits: number
  misses: number
  hit_rate: number | null
  avg_ret_pct: number | null
  avg_excess_pct: number | null
}

export interface HitStatsResponse {
  stats: HitStatRow[]
  horizons: number[]
  latest_settled_at: string | null
  disclaimer: string
}
