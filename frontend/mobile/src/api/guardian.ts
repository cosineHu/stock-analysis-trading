// 策略守护 run 只读 API（M86——M11-P4「TSP 实验室战报只读移动面」）：
// 列表/详情只读，无 adopt/drop/run 写面（设计防漂移：写操作留在桌面）。
// 端点对偶 GuardianTspController（/api/backtest/guardian/runs*，按用户隔离）。

import { apiGet } from './client'

export interface GuardianRunRow {
  run_id: string
  status: string
  request?: Record<string, unknown>
  created_at?: string
  updated_at?: string
  started_at?: string | null
  finished_at?: string | null
  error?: string | null
  progress?: unknown
  /** succeeded 族附全文（守护报告 JSON，桌面 GuardianRunExe 产出）。 */
  summary?: Record<string, unknown>
}

export const guardianApi = {
  runs: (limit = 20) =>
    apiGet<{ items: GuardianRunRow[] }>(`/backtest/guardian/runs?limit=${limit}`),
  run: (id: string) =>
    apiGet<GuardianRunRow>(`/backtest/guardian/runs/${encodeURIComponent(id)}`),
}
