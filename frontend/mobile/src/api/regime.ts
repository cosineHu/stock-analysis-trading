// 市场环境 API（M11-P1 票）：RegimeTspController + /api/regime/coverage 只读
// 镜像（桌面 custom Regime 页同源数据面）。纯本地计算（零外呼）：enriched
// 分区逐日聚合 → 5 档 state 打分 + 情绪周期六阶段（EMA 平滑 + 2 日确认 +
// 弱档否决，上游 market_phase.md 同语义；平均段长 ~9.7 天）。
// 裸投影（无 COLA 信封，client 层自适应直返）。
// 零编造口径：row=null（尚未重算/无分区）如实空态；promo_rate 池不足 10 家
// 为 null；ladder_completeness 高度<3 为 null；top_mainlines 恒空（主线识别
// 依赖 concept/industry rank 面，本部署未接入——REGIME-ML-001，不渲染主线区）。
import { apiGet } from './client'
import type { AnalysisStrategyRef } from './strategies'

/** 5 档环境状态（strong/lean_strong/range/lean_weak/weak） */
export type RegimeState = 'strong' | 'lean_strong' | 'range' | 'lean_weak' | 'weak'

/** 情绪周期六阶段（climax 高潮 > rally 主升 > ebb 退潮 > ignite 启动 > ice 冰点 > repair 修复兜底） */
export type MarketPhase = 'ice' | 'ignite' | 'rally' | 'climax' | 'ebb' | 'repair'

export interface RegimeRow {
  date: string
  state: RegimeState
  /** 4 维综合分（赚钱/投机/抗跌/趋势） */
  score: number
  limit_up: number
  limit_down: number
  broken_limit: number
  max_consecutive: number
  seal_rate: number
  up_count: number
  down_count: number
  up_ratio: number
  index_pct: number
  above_ma20_pct: number
  total_amount: number
  avg_turnover: number
  avg_pct: number
  median_pct: number
  strong_up_pct: number
  strong_down_pct: number
  profit_score: number
  speculation_score: number
  resilience_score: number
  trend_score: number
  first_board: number
  ge2_count: number
  ge3_count: number
  ge5_count: number
  /** 梯队完整度；高度 <3 为 null（小样本噪声不填 0） */
  ladder_completeness: number | null
  promo_pool: number
  /** 晋级率；昨日连板池不足 10 家为 null */
  promo_rate: number | null
  phase: MarketPhase
}

export interface RegimeStateDist {
  state: RegimeState
  label: string
  count: number
  pct: number
}

export interface RegimeSegment {
  phase: MarketPhase
  label: string
  start: string
  end: string
  days: number
  avg_height: number
  avg_first_board: number
  avg_ge2: number
  /** 可为 null（段内全 null 时） */
  avg_promo: number | null
  avg_seal_rate: number
  /** 本部署恒空（REGIME-ML-001） */
  top_mainlines: unknown[]
}

export const regimeApi = {
  // M12-P1：suggested_strategies = 当前阶段→DSA 分析框架路由（轻量行，详情走 analysisStrategyApi.detail）
  latest: () => apiGet<{ row: RegimeRow | null; suggested_strategies?: AnalysisStrategyRef[] }>('/regime/latest'),
  states: (days = 60) =>
    apiGet<{ distribution: RegimeStateDist[]; days: number }>(`/regime/states?days=${days}`),
  phases: () =>
    apiGet<{ segments: RegimeSegment[]; total: number }>('/regime/phases'),
  /**
   * 历史环境时序（M13-P1 时光机数据面）：升序 rows（RegimeRow 同形）。
   * limit 仅「最近 N 天」模式（1-1000 服务端钳制）；range 模式传 start/end。
   */
  history: (limit = 60) =>
    apiGet<{ rows: RegimeRow[]; total: number }>(`/regime/history?limit=${limit}`),
  historyRange: (start: string, end: string) =>
    apiGet<{ rows: RegimeRow[]; total: number }>(
      `/regime/history?start=${start}&end=${end}`,
    ),
  coverage: () =>
    apiGet<{ rows: number; earliest_date: string | null; latest_date: string | null }>(
      '/regime/coverage',
    ),
}
