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
  tiers: LimitLadderTier[]
  /** 双方向涨跌停计数(修正后, 不论当前 direction) */
  counts?: { up: number; down: number }
  sealed_ready?: boolean
  sealed_age?: number | null
  sealed_counts?: { real: number; fake: number; pending: number }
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
