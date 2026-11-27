import { apiGet } from './client'
import { appendLaunchOptions, type LaunchOptions } from '../lib/backtestLaunch'

// 回测 API（M14-P3 票）：策略回测的移动面——历史 runs（V40 backtest_runs 留痕
// 表读面）+ 发起（/strategy/stream SSE，桌面 TSP strategy_stream 同构直连）。
//
// 红线（VT 纪律，LabPage 同源）：回测结果是历史模拟事实，指标好坏解读留给
// 用户；不评分、不排行、不推荐；页脚固定免责行。
//
// SSE 不走 fetch 封装：页面以原生 EventSource 消费 /strategy/stream（cookie
// 同源自动携带；Query 全参数 = BacktestRequests.fromQuery 键名）。事件：
// progress{day,total,date,equity} / done(完整结果) / error{message}。

/** 回测策略目录行（GET /strategies，StrategyTspController 投影子集） */
export interface BacktestStrategyOption {
  id: string
  name: string
  description: string | null
}

/** 历史 run 行（GET /backtest/runs 列表投影） */
export interface BacktestRunRow {
  run_key: string
  strategy_id: string
  status: 'SUCCEEDED' | 'FAILED' | 'CANCELLED'
  start_date: string | null
  end_date: string | null
  duration_ms: number | null
  created_at: number | null
  data_stale: boolean
  total_return: number | null
  max_drawdown: number | null
  sharpe: number | null
  n_trades: number | null
}

/** run 详情（GET /backtest/runs/{run_key}；request/metrics 为原始 jsonb 投影） */
export interface BacktestRunDetail {
  run_key: string
  strategy_id: string
  status: string
  error_summary: string | null
  start_date: string | null
  end_date: string | null
  duration_ms: number | null
  created_at: number | null
  request: Record<string, unknown>
  metrics: Record<string, unknown> | null
  data_revisions: Record<string, string> | null
  data_stale: boolean
  disclaimer: string
}

/** done 事件的完整结果载荷（StrategyBacktestResult 契约形状子集） */
export interface BacktestResultPayload {
  run_id: string
  stats: Record<string, unknown>
  elapsed_ms: number
  error: string | null
}

export const backtestApi = {
  /** 回测策略目录（CrossSectionalStrategy 已由后端排除；load_errors 忽略） */
  strategies: () =>
    apiGet<{ strategies: BacktestStrategyOption[] }>('/strategies'),
  /** 本人 runs 倒序（limit 1..100 缺省 20；status 可选过滤） */
  runs: (limit = 20, status?: string) => {
    const qs = new URLSearchParams({ limit: String(limit) })
    if (status) qs.set('status', status)
    return apiGet<{ runs: BacktestRunRow[] }>(`/backtest/runs?${qs}`)
  },
  /** 单条详情（跨用户/不存在 404 → ApiError） */
  run: (runKey: string) =>
    apiGet<BacktestRunDetail>(`/backtest/runs/${encodeURIComponent(runKey)}`),
}

/** SSE 流 URL（Query 全参数；strategy_id 必填，start/end 缺省由后端 resolveWindow 补；
 * options 携带价格口径/策略化仓位——缺省值不发，与旧链接同形） */
export function strategyStreamUrl(
  strategyId: string,
  start?: string,
  end?: string,
  options?: LaunchOptions,
): string {
  const qs = new URLSearchParams({ strategy_id: strategyId })
  if (start) qs.set('start', start)
  if (end) qs.set('end', end)
  if (options) appendLaunchOptions(qs, options)
  return `/api/backtest/strategy/stream?${qs}`
}

// ===== 查询键（react-query；前缀 'backtest' 移动端独占） =====

export const backtestQK = {
  strategies: ['backtest', 'strategies'] as const,
  runs: (limit: number) => ['backtest', 'runs', limit] as const,
  run: (runKey: string | null) => ['backtest', 'run', runKey] as const,
}
