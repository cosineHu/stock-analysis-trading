// /api/screener/limit-ladder 连板梯队端点（ScreenerTspController，M3-02 官方口径，
// 移动化只读）。TSP 风格原生 JSON（无 COLA 信封）→ client.ts 原样直返。
// 类型形状 = 桌面 lib/api.ts LimitLadderResult 同形（snake_case）。
import { apiGet } from './client'

export interface LimitLadderStock {
  symbol: string
  name?: string | null
  close?: number | null
  change_pct?: number | null
  consecutive_limit_ups?: number | null
  consecutive_limit_downs?: number | null
  status?: 'limit_up' | 'broken' | 'failed' | 'limit_down' | 'recovery' | null
  /** 五档 sealed: real=真封板, fake=假涨停(已归炸板), pending=待确认, null=降级/无能力 */
  sealed_status?: 'real' | 'fake' | 'pending' | null
  /** 封单量(买一/卖一量), 仅真封板有值 */
  sealed_vol?: number | null
  is_one_word?: boolean
}

export interface LimitLadderTier {
  boards: number
  count: number
  stocks: LimitLadderStock[]
}

export interface LimitLadderResult {
  as_of: string
  /**
   * [M126] 昨日面日 = `as_of` 之前最近的 enriched 分区（断板/晋级率的基准分区）；
   * 无更早分区 → null。**「昨日」只能取这个键**：按设备时钟推昨日必错
   * （M127 实证 ConceptPage 同月回绕在月末算出 2026-11-31 / 2026-12-30 这类
   * 不存在的日子，且算出的「昨日」比 `as_of` 晚三天，跃升列整列编数）。
   */
  prev_as_of?: string | null
  tiers: LimitLadderTier[]
  /** 双方向涨跌停计数(修正后, 不论当前 direction) */
  counts?: { up: number; down: number }
  sealed_ready?: boolean
  sealed_age?: number | null
  sealed_counts?: { real: number; fake: number; pending: number }
  /** 连板晋级率（M17-P2，纯 enriched 口径）：from=N → 昨日 N 板今日晋级 N+1 板比例 */
  promotion?: PromotionRow[]
}

/** 晋级率行：rate=null 表示昨日该层 0 样本（分母缺不冒充 0%）；后端缺分区时数组缺省 */
export interface PromotionRow {
  from: number
  yesterday: number
  today: number
  rate: number | null
  /** [M25-P1] 该层昨日成员中今日晋级 N+1 板的（symbol 升序；name 后端批量回填，缺名 null） */
  promoted?: PromotionMember[]
  /** [M25-P1] 该层昨日成员中未晋级的（断板名单，symbol 升序） */
  broken?: PromotionMember[]
}

/** 晋级率行的成员（[M25-P1]） */
export interface PromotionMember {
  symbol: string
  name: string | null
}

export const ladderApi = {
  /** 连板梯队（direction=down 为连跌梯队） */
  ladder: (asOf?: string, direction?: 'up' | 'down') => {
    const params = new URLSearchParams()
    if (asOf) params.set('as_of', asOf)
    if (direction === 'down') params.set('direction', 'down')
    const qs = params.toString()
    return apiGet<LimitLadderResult>(`/screener/limit-ladder${qs ? `?${qs}` : ''}`)
  },
}
