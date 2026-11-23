// 模拟盘 API（mobile-paper 票）：PaperTspController 核心端点协议镜像
// （桌面 custom/paper 同构——移动面为**单账户 default 的建户初始化/总览/
// 持仓/委托/成交/下单/撤单**；多账户管理、冻结、跟单规则、回合明细留桌面）。
// M37：建户收编移动端（此前死胡同「请先在桌面端创建账户」）——仅 default
// 单账户初始化，费率三参/queue_limit_orders 走后端默认，高级设置留桌面。
// 语义要点（后端资金记账域）：
//  - 收盘后市价单排队（status=pending）到下一开盘撮合——T+1 语义，非 bug；
//  - 卖出带 T+1 可卖约束（available_qty）；费用 = 佣金 + 印花税（卖出）+ 滑点；
//  - 归档/撤单：DELETE /orders/{id} 仅对 pending 有效。
import { apiDelete, apiGet, apiPost } from './client'

export interface PaperAccount {
  id: string
  name?: string
  initial_cash: number
  cash: number
  status: 'active' | 'frozen'
  created_at: string
}

export interface PaperHolding {
  symbol: string
  asset_type: string
  qty: number
  avg_cost: number
  last_price: number
  market_value: number
  pnl: number
  pnl_pct: number
  /** T+1 可卖数量 */
  available_qty: number
}

export interface PaperOverview {
  initialized: boolean
  account_id?: string
  account_name?: string
  status?: 'active' | 'frozen'
  cash?: number
  market_value?: number
  total?: number
  total_pnl?: number
  initial_cash?: number
  estimating?: boolean
  holdings?: PaperHolding[]
  fees?: { commission_pct: number; stamp_tax_pct: number; slippage_bps: number }
}

export interface PaperOrder {
  id: string
  symbol: string
  asset_type: string
  side: 'buy' | 'sell'
  qty: number
  order_type: 'market' | 'next_open' | 'close'
  status: 'pending' | 'filled' | 'cancelled' | 'expired'
  ref_price?: number | null
  postponed: number
  created_at: string
  filled_at?: string | null
  fill_price?: number | null
  fees?: number | null
  reason?: string | null
}

export interface PaperFill {
  seq: number
  ts: string
  date: string
  order_id: string | null
  symbol: string
  side: 'buy' | 'sell' | 'corp_action'
  qty?: number
  price?: number
  fee?: number
  kind?: 'fill' | 'corp_action'
}

/** FIFO 配对回合（GET /paper/rounds；键集与桌面 custom/paper 同源） */
export interface PaperRound {
  symbol: string
  open_date: string
  close_date: string
  qty: number
  pnl: number
  pnl_pct: number
  holding_days: number
}

/** 回合统计（GET /paper/stats 裸对象，不包 stats 键）。空账户如实全 0 / null。 */
export interface PaperStats {
  rounds: number
  /** 百分比数值（后端已 ×100，如 66.67） */
  win_rate: number
  /** 盈亏比；无亏损回合 → null（不是 0，避免「0 倍」误导） */
  profit_loss_ratio: number | null
  avg_holding_days: number
  realized_pnl: number
  /** 最大回撤（百分比数值）；净值不足 2 点 → null */
  max_drawdown: number | null
}

export const paperApi = {
  /** 建户（M37）：initial_cash 必填正数（元）；name 缺省由后端取账户 id；
   *  费率/排队策略走后端默认（桌面 PaperSettings 管高级项）。已存在 → 400 报错。 */
  createAccount: (body: { initial_cash: number; name?: string }) =>
    apiPost<{ account: PaperAccount }>('/paper/account', body),
  overview: () => apiGet<PaperOverview>('/paper/overview'),
  positions: () => apiGet<{ holdings: PaperHolding[]; initialized: boolean }>('/paper/positions'),
  orders: () => apiGet<{ orders: PaperOrder[] }>('/paper/orders'),
  trades: () => apiGet<{ fills: PaperFill[] }>('/paper/trades'),
  /** M110：回合统计 + 回合明细（此前桌面独有，移动端「留桌面」边界收窄） */
  stats: () => apiGet<PaperStats>('/paper/stats'),
  rounds: () => apiGet<{ rounds: PaperRound[] }>('/paper/rounds'),
  /** 下单：order_type market|next_open|close（收盘后 market 排队到下一开盘） */
  placeOrder: (body: { symbol: string; side: 'buy' | 'sell'; qty: number; order_type: string; ref_price?: number }) =>
    apiPost<{ order: PaperOrder }>('/paper/orders', body),
  /** 撤单：仅 pending 有效 */
  cancelOrder: (orderId: string) =>
    apiDelete<{ ok: boolean }>(`/paper/orders/${encodeURIComponent(orderId)}`),
  /** M112 净值序列（benchmark_close 仅真实读到 000300.SH 才有键，缺席=不画基准线） */
  nav: () => apiGet<{ nav: PaperNavPoint[] }>('/paper/nav'),
  /** M112 全账户横向对比（空壳目录不进；nav 对无 benchmark——基准线用 nav()） */
  compare: () => apiGet<{ accounts: PaperCompareRow[] }>('/paper/compare'),
}

// ── M112 净值曲线 + 账户对比（移动只读；写面/参数化在桌面）──

/** GET /paper/nav 行：benchmark_close 仅真实读到 000300.SH 才有键，否则缺席（零编造口径）。 */
export interface PaperNavPoint {
  date: string
  cash?: number | null
  mv?: number | null
  nav: number
  benchmark_close?: number | null
}

/** GET /paper/compare 行（26 键投影的移动消费子集；pnl_pct/day_change_pct 为百分比数值）。 */
export interface PaperCompareRow {
  account: string
  name: string
  status: string
  initial_cash: number
  total: number
  cash: number
  market_value: number
  total_pnl: number
  pnl_pct: number | null
  rounds: number
  win_rate: number | null
  profit_loss_ratio: number | null
  max_drawdown: number | null
  holdings_count: number
  estimating: boolean
  live_total: number | null
  live_pnl_pct: number | null
  last_nav_date: string | null
  day_change_pct: number | null
  auto_enabled: number
  auto_rules: { name: string; match_kind: string; match_id: string; side: string; enabled: boolean }[]
  nav: { date: string; nav: number }[]
}

