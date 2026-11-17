// 异动雷达 API（mobile-abnormal 票）：AbnormalTspController 2 个只读端点协议
// 镜像（桌面 custom/abnormal 同构）。语义要点：
//  - overview：多窗口（3d/10d/30d）「贴近异动线」度——每条规则按板块给
//    up/down 阈值（小数比例，0.3 = 30%），closeness = |value| / threshold
//    （≥1 = 触线）；max_closeness 取各窗口最大，服务端已降序；status ∈
//    triggered（触线）/ edge（临界）/ watch（观察）。
//  - intraday：单日强异动面（振幅/5日量比/换手/连板/信号标签），末位按
//    优先级序；null 字段如实（换手缺源不补零，ADR-0003）。
import { apiGet } from './client'

export interface AbnormalWindow {
  /** 窗口实际涨跌幅（小数比例，0.7277 = 72.77%） */
  value: number
  /** 该窗口触线阈值（小数比例） */
  threshold: number
  /** 贴近度 = |value| / threshold；≥1 触线 */
  closeness: number
}

export type AbnormalStatus = 'triggered' | 'edge' | 'watch'

export interface AbnormalRow {
  symbol: string
  name: string | null
  board: string | null
  st: boolean
  close: number | null
  /** 实时涨跌叠加后的当日涨跌幅（小数比例） */
  rt_pct: number | null
  windows: Record<string, AbnormalWindow>
  max_closeness: number
  status: AbnormalStatus
}

export interface AbnormalRule {
  board: string
  st: boolean
  thresholds: Record<string, { up: number; down: number }>
  note: string
}

export interface AbnormalOverview {
  /** 服务端时刻（秒制浮点） */
  asof: number
  cache_date: string | null
  bench_rt_pct: number
  includes_today: boolean
  rules: AbnormalRule[]
  counts: { triggered: number; edge: number; watch: number }
  rows: AbnormalRow[]
}

export interface IntradayRow {
  symbol: string
  name: string | null
  close: number | null
  change_pct: number | null
  /** 振幅（小数比例） */
  amplitude: number | null
  vol_ratio_5d: number | null
  turnover_rate: number | null
  consecutive_limit_ups: number
  signals: string[]
}

export interface AbnormalIntraday {
  cache_date: string | null
  counts: Record<string, number>
  rows: IntradayRow[]
}

export const abnormalApi = {
  /** GET /api/abnormal/overview：min_closeness ∈ 0..1（false=全量观察线以上），limit ≤ 1000 */
  overview: (minCloseness = 0.5, limit = 200) =>
    apiGet<AbnormalOverview>(
      `/abnormal/overview?min_closeness=${minCloseness}&limit=${limit}`,
    ),
  /** GET /api/abnormal/intraday：limit ≤ 2000 */
  intraday: (limit = 200) =>
    apiGet<AbnormalIntraday>(`/abnormal/intraday?limit=${limit}`),
}
