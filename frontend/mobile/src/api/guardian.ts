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

/** 守护档案投影子集（overview items；M107 只读镜像只用状态与告警位）。 */
export interface GuardianProfile {
  strategy_id: string
  name?: string | null
  status?: string
  status_reason?: string | null
  status_since?: string | null
  checks_count?: number
  consecutive_watch?: number
  alert?: boolean
}

export interface GuardianRunLite {
  run_id: string
  status: string
  created_at?: string
}

export interface GuardianOverview {
  items?: GuardianProfile[]
  /** 全局守护配置五键（SYSTEM 层单份；移动端只读展示关键两项） */
  config?: { guardian_schedule_enabled?: boolean; guardian_watch_pct?: number }
  active_run?: GuardianRunLite | null
}

export const guardianApi = {
  runs: (limit = 20) =>
    apiGet<{ items: GuardianRunRow[] }>(`/backtest/guardian/runs?limit=${limit}`),
  run: (id: string) =>
    apiGet<GuardianRunRow>(`/backtest/guardian/runs/${encodeURIComponent(id)}`),
  /** 档案池 + 配置 + 进行中 run（M107：读面登录即可，写面 ADMIN）。 */
  overview: () => apiGet<GuardianOverview>('/backtest/guardian/overview'),
}
