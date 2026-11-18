import { apiGet } from './client'

// 实验室战报 API（M12-P4 票）：mining sidecar 批量回测的只读移动面。
// 后端 MiningTspController（/api/backtest/mining/*）——发起新 run 不在此票
// （桌面/桌面助手面已有），移动端只读：run 列表 + 战报详情（VT 方法论纪律：
// 战报是历史数据挖掘结果，样本外指标不代表未来收益，不构成荐股）。

export interface MiningRunRow {
  run_id: string
  signature: string
  status: string
  source: string
  created_at: number
  finished_at: number | null
  request: {
    asset_type?: string
    strategy_ids?: string[]
    factor_names?: string[]
    start?: string
    end?: string
    budget_profile?: string
  }
  summary: {
    candidate_count?: number
    valid_fold_count?: number
    confidence?: string
    elapsed_ms?: number
    error?: string
  } | null
  error: string | null
}

/** 候选（因子组合 / 策略组合；OOS = 样本外） */
export interface MiningCandidate {
  signature: string
  name: string
  kind: string
  strategy_id: string | null
  regime_state: string
  score: number
  oos_return: number
  oos_sharpe: number
  oos_worst_sharpe: number
  oos_max_drawdown: number
  oos_positive_fold_ratio: number
  oos_n_trades: number
  confidence: string
  valid_folds: number
  skipped_folds: number
}

export interface MiningResult {
  run_id: string
  methodology_version: string
  algorithm_version: string
  data_as_of: string
  summary: {
    factor_count?: number
    selected_factor_count?: number
    candidate_count?: number
    valid_fold_count?: number
    skipped_fold_count?: number
    confidence?: string
    budget_exhausted?: boolean
    elapsed_ms?: number
    peak_rss_bytes?: number
  }
  factors: unknown[]
  candidates: MiningCandidate[]
}

export const miningApi = {
  runs: () => apiGet<{ items: MiningRunRow[] }>('/backtest/mining/runs'),
  result: (runId: string) =>
    apiGet<MiningResult>(`/backtest/mining/runs/${encodeURIComponent(runId)}/result`),
}
