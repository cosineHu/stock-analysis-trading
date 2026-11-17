// 决策信号 API（M11-P3 票）：DecisionSignalTspController GET /api/decision-signals
// 只读镜像（DSA decision_scale 移植面——五档带/Beta 先验权重/止损回填语义在
// 后端 app/decision）。数据来源 = AI 个股分析报告落库后的派生信号；本部署
// 报告归档恒空 → signals 恒 []（如实空态，不造行）。
import { apiGet } from './client'

export interface DecisionSignal {
  id: string
  symbol: string
  trade_date: string
  /** buy/hold/watch/sell 等（DSA action 语义） */
  action: string
  score: number
  confidence: string
  entry_price: number | null
  stop_price: number | null
  target_price_1: number | null
  target_price_2: number | null
  base_close: number | null
  eval_status: string
  scale: string
  /** 止损为占位回填时 true（保守档 -3%，非编造口径） */
  stop_backfilled: boolean
  guardrail_reason?: string | null
}

export const decisionApi = {
  list: (limit = 50) =>
    apiGet<{ signals: DecisionSignal[]; stats: Record<string, unknown> }>(
      `/decision-signals?limit=${limit}`,
    ),
}
