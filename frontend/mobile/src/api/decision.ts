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
  /** [M18-P1] 单视野评估块（含 four_price 四价触达；键缺 = 未扫/不适用） */
  eval_1d?: EvalBlock | null
  eval_3d?: EvalBlock | null
  eval_5d?: EvalBlock | null
  eval_10d?: EvalBlock | null
}

/** 单视野评估块：hit=null 表示 watch 无方向（不参与统计） */
export interface EvalBlock {
  close: number | null
  ret_pct: number | null
  hit: boolean | null
  /** [M18-P1] 四价触达块：buy 且 entry/stop/target_1 三价齐在盘才有此键 */
  four_price?: FourPriceBlock
}

/**
 * 四价触达块（[M18-P1]）：未触达的项目键缺（不造 false）；first_touch 只在
 * 至少一类触达时出现。day = 首触日相对基准日的交易日偏移。
 * 同日双触 → same_day（不猜日内先后，零编造）。
 */
export interface FourPriceBlock {
  /** 任一日 low ≤ entry ≤ high（区间覆盖语义，跳空越过 = false 如实） */
  entry_touched: boolean
  stop_hit?: boolean
  stop_day?: number
  target1_hit?: boolean
  target1_day?: number
  target2_hit?: boolean
  target2_day?: number
  first_touch?:
    | 'stop_then_target'
    | 'target_then_stop'
    | 'same_day'
    | 'stop'
    | 'target1'
    | 'target2'
}

/** 四价触达全局统计（[M18-P2]：纯计数呈现，不回流 Beta 权重） */
export interface FourPriceStats {
  sample: number
  target1_touch_rate: number | null
  stop_touch_rate: number | null
  stop_first_ratio: number | null
}

/** per-action Beta 后验权重（±20% 夹幅；纯统计不自动调权，荐股红线） */
export interface ActionStat {
  action: string
  hits: number
  misses: number
  sample: number
  posterior_mean: number
  weight: number
}

export interface DecisionStats {
  actions?: ActionStat[]
  four_price?: FourPriceStats
}

export const decisionApi = {
  list: (limit = 50) =>
    apiGet<{ signals: DecisionSignal[]; stats: DecisionStats }>(
      `/decision-signals?limit=${limit}`,
    ),
}
