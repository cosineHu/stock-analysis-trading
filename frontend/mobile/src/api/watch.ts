// 看盘 / 自选 / K 线端点族（票 M9-02）——TSP 风格原生 JSON（ADR-0006，无 COLA 信封；
// client.ts 对无 success 字段响应原样返回，故本模块类型即线上真实形状）。
//
// 契约来源（形状以后端 controller 实测为准）：
//  - docs/api-contract.md §2.3（kline）/ §2.4（watchlist）
//  - WatchlistTspController（票 M3-01）/ KlineTspController（票 19）
//
// 实测要点：
//  - Quote（WatchlistQuoteQryExe#shape）：{ symbol, name, price, pct, close, change_pct }，
//    pct ≡ change_pct = (last-prev)/prev*100（百分数，非小数）；缺源字段 null 不补零；
//    仅含快照缓存命中的标的（盘外/未入轮询池的标的不出行）。
//  - WatchlistEntry（WatchlistExe#entryShape）：{ symbol, added_at, note, name, group_ids }，
//    name 恒 null（名称表未建，前端名称走 /api/kline/instruments/names 或 Quote.name）。
//  - WatchlistGroup（WatchlistExe#groupShape）：{ id, name, color }，id 为字符串数字。
//  - K 线：后端仅原生 日线（/api/kline/daily）与 1 分钟（/api/kline/minute-range），
//    无 15m/60m 聚合端点 → 前端由 minute-range 客户端重采样（见 WatchPage）。
import { ApiError, apiGet, apiPost, apiPut, loginPath } from './client'
import { getApiBase, isNative, joinApiBase } from './native'

/** 行情快照轮询间隔（票面：15s，useQuery refetchInterval） */
export const QUOTE_REFRESH_MS = 15_000

// ------------------------------------------------------------ 类型（§2.4）

export interface WatchlistEntry {
  symbol: string
  /** ISO-8601；后端截断到秒，新增行恒非 null，类型保留 null 兜底 */
  added_at: string | null
  note: string
  /** 后端恒 null（不臆造名称），字段保留以对齐契约 */
  name: string | null
  /** 所属分组 id（字符串数字）；空数组 = 未分组 */
  group_ids: string[]
  /** 标记持仓布尔位（非分组语义；「持仓」分区按此过滤） */
  position_flag?: boolean
}

export type WatchlistGroupColor =
  | 'sky' | 'blue' | 'indigo' | 'violet' | 'fuchsia' | 'rose'
  | 'orange' | 'amber' | 'lime' | 'emerald' | 'teal' | 'cyan'

export interface WatchlistGroup {
  /** 字符串数字（契约：id 为字符串） */
  id: string
  name: string
  color: WatchlistGroupColor | string
  /** 分组统计（stock-detail-groups 票）：成员数 + 最近交易日均涨幅（enriched 口径） */
  count?: number
  avg_change_pct?: number | null
}

/**
 * 行级行情新鲜度（M148，后端 QuoteFreshness 投影）：每行带「这条报价是什么状态、
 * 为什么」的自述。state 取值 live / delayed / stale / historical / missing /
 * unknown / paused / disabled（historical = 历史面或休盘，非异常）。
 */
export interface QuoteFreshnessState {
  state: 'live' | 'delayed' | 'stale' | 'historical' | 'missing' | 'unknown' | 'paused' | 'disabled' | string
  /** 人类可读原因（后端中文文案，原样展示） */
  message: string
  /** 数据日期 yyyy-MM-dd（有 quote_ts 时以它为准） */
  data_date?: string | null
  /** 行情时间戳（epoch ms；日线兜底行 null） */
  quote_ts?: number | null
  checked_at?: number
  max_age_ms?: number
}

/** GET /api/watchlist/quotes 行（缓存命中子集，按自选列表序） */
export interface Quote {
  symbol: string
  name: string | null
  price: number | null
  /** 涨跌幅（百分数）；≡ change_pct，缺源 null */
  pct: number | null
  /** 昨收 */
  close: number | null
  change_pct: number | null
  /** 行级新鲜度（M148；历史后端无此键 → undefined，前端按「无自述」处理） */
  quote_freshness?: QuoteFreshnessState | null
}

// ------------------------------------------------------------ 类型（§2.3）

/** KlineRow（前复权 OHLCV + 指标列；后端 null 指标键整键省略，故均为可选 number） */
export interface KlineDailyRow {
  symbol?: string
  date: string
  open: number
  high: number
  low: number
  close: number
  volume?: number
  amount?: number
  change_pct?: number
  ma5?: number
  ma10?: number
  ma20?: number
  ma30?: number
  ma60?: number
  vol_ma5?: number
  vol_ratio_5d?: number
  macd_dif?: number
  macd_dea?: number
  macd_hist?: number
  rsi_6?: number
  rsi_14?: number
  rsi_24?: number
  boll_upper?: number
  boll_lower?: number
  kdj_k?: number
  kdj_d?: number
  kdj_j?: number
  atr_14?: number
  // M53（后端 2026-11-21：tsp compute_limit_signals 投影回移）——仅 stock 面出键；
  // ETF/index 整组键缺（键缺 = 不适用，不是 null）。判定价已烘焙 ±0.005 容差。
  raw_close?: number | null
  raw_high?: number | null
  raw_low?: number | null
  limit_up_price?: number | null
  limit_down_price?: number | null
  consecutive_limit_ups?: number | null
  consecutive_limit_downs?: number | null
  signal_limit_up?: boolean | null
  signal_limit_down?: boolean | null
  signal_broken_limit_up?: boolean | null
  signal_limit_down_recovery?: boolean | null
}

/** MinuteKlineRow：datetime 形如 "yyyy-MM-dd HH:mm"（Asia/Shanghai 墙钟）；
 *  部分源无真实分钟 open / 未披露量额 → null（不补零） */
export interface MinuteKlineRow {
  datetime: string
  open: number | null
  high: number
  low: number
  close: number
  volume: number | null
  amount: number | null
}

export interface MinuteKlineSession {
  date: string
  prev_close: number | null
  rows: MinuteKlineRow[]
}

export interface MinuteRangeResponse {
  symbol: string
  asset_type: string
  requested_days: number
  sessions: MinuteKlineSession[]
  source: 'local' | 'none' | string
}

export interface InstrumentSearchResult {
  symbol: string
  name: string
  code: string
  asset_type?: string
}

// ------------------------------------------------------------ enriched（§2.4）

/**
 * GET /api/watchlist/enriched 行（WatchlistEnrichedQryExe#enriched）。
 *
 * 相比 /quotes（缓存命中子集、仅价格面），本端点是「自选全量 + 指标列 + 扩展列
 * 投影」的重面：股票行额外带涨跌停判定价与 `pct_since_added`；请求
 * `ext_columns=configId.fieldName` 时行上附 `configId__fieldName` 键（数值列为
 * number，string 字段如概念/行业为原字符串，缺格 null 但键恒在）。
 */
export interface WatchlistEnrichedRow {
  symbol: string
  name?: string | null
  date?: string | null
  close?: number | null
  change_pct?: number | null
  /** 加入以来涨跌幅（小数口径）；加入日超窗口/无 added_at → null */
  pct_since_added?: number | null
  added_at?: string | null
  limit_up_price?: number | null
  limit_down_price?: number | null
  [key: string]: unknown
}

export interface WatchlistEnriched {
  rows: WatchlistEnrichedRow[]
  /** 行情截面日（无数据 → null） */
  as_of: string | null
  /** 按资产类型的行情日期（本仓三类同源同 as_of） */
  dates?: Record<string, string | null>
  elapsed_ms?: number
}

// ------------------------------------------------------------ query key

export const watchQK = {
  /** 前缀键：invalidateQueries({ queryKey: watchQK.all }) 一并失效三族 */
  all: ['watchlist'] as const,
  entries: ['watchlist', 'entries'] as const,
  quotes: ['watchlist', 'quotes'] as const,
  groups: ['watchlist', 'groups'] as const,
  /** 扩展列投影截面（键带 spec——不同 spec 是不同取数） */
  enriched: (extColumns: string) => ['watchlist', 'enriched', extColumns] as const,
}

// ------------------------------------------------------------ DELETE 补位

/**
 * client.ts（共享文件，本票只读）仅暴露强制 GET/POST 的 apiGet/apiPost；
 * watchlist 族的 DELETE 端点在此按同款约定补齐：401 跳登录、COLA 信封兼容解包。
 */
async function apiDelete<T>(path: string): Promise<T> {
  const p = path.startsWith('/api') ? path : `/api${path.startsWith('/') ? path : `/${path}`}`
  // 原生壳走绝对地址（与 client.ts 同款 getApiBase 前缀）；Web 保持同源相对路径
  const url = isNative() ? joinApiBase(getApiBase(), p) : p
  const res = await fetch(url, {
    method: 'DELETE',
    credentials: 'same-origin',
    headers: { Accept: 'application/json' },
  })
  if (res.status === 401) {
    if (typeof window !== 'undefined' && !window.location.pathname.endsWith('/login')) {
      window.location.replace(loginPath())
    }
    throw new ApiError('未登录或会话已过期', 'UNAUTHORIZED')
  }
  let body: Record<string, unknown> | null = null
  try {
    body = (await res.json()) as Record<string, unknown>
  } catch {
    /* 非 JSON 响应体：走 HTTP 状态分支 */
  }
  if (body && body.success === false) {
    const candidates: unknown[] = [body.errMessage, body.message, body.detail]
    const msg =
      candidates.find((v): v is string => typeof v === 'string' && v.length > 0) ?? '业务处理失败'
    throw new ApiError(msg, typeof body.errCode === 'string' ? body.errCode : '')
  }
  if (!res.ok) throw new ApiError(`${res.status} ${res.statusText}`)
  if (body && body.success === true && 'data' in body) return body.data as T
  return body as T
}

// ------------------------------------------------------------ API

export const watchApi = {
  /** GET /api/watchlist → { symbols: WatchlistEntry[] }（列表序 = sort 升序，新加在前） */
  list: () => apiGet<{ symbols: WatchlistEntry[] }>('/watchlist'),
  /** POST /api/watchlist（重复添加 = 幂等合并；note 缺省不改写为空由后端兜底） */
  add: (symbol: string, groupId: string | null = null) =>
    apiPost<{ symbols: WatchlistEntry[] }>('/watchlist', { symbol, group_id: groupId }),
  /** DELETE /api/watchlist/{symbol}（不存在 → 静默 200 返回现状） */
  remove: (symbol: string) =>
    apiDelete<{ symbols: WatchlistEntry[] }>(`/watchlist/${encodeURIComponent(symbol)}`),
  /** PUT /api/watchlist/{symbol}/position：标记/取消持仓（布尔条目标记；不存在 404） */
  setPosition: (symbol: string, position: boolean) =>
    apiPut<{ symbols: WatchlistEntry[] }>(
      `/watchlist/${encodeURIComponent(symbol)}/position`,
      { position },
    ),
  /** GET /api/watchlist/groups → { groups: WatchlistGroup[] }（分组栏序） */
  groups: () => apiGet<{ groups: WatchlistGroup[] }>('/watchlist/groups'),
  /** PUT /api/watchlist/{symbol}/group：单分组指派（group_id=null 移出到未分组；mobile-groups 票） */
  setSymbolGroup: (symbol: string, groupId: string | null) =>
    apiPut<{ symbols: WatchlistEntry[] }>(
      `/watchlist/${encodeURIComponent(symbol)}/group`,
      { group_id: groupId },
    ),
  /** POST /api/watchlist/import-codes：粘贴代码批量导入解析报告（mobile-import 票）——
   *  多分隔符（空白/逗号/分号/顿号/半全角竖线）后端解析 + instruments 目录匹配；
   *  两段式语义：本端点只解析报告，matched 代码由调用方 batchAdd 入库 */
  importCodes: (text: string) =>
    apiPost<{
      provider: string
      codes: string[]
      candidates: { code: string; matched: boolean; already_in_watchlist: boolean; symbol?: string | null }[]
      matched_count: number
      unmatched_count: number
    }>('/watchlist/import-codes', { text }),
  /** POST /api/watchlist/batch：批量入库（体 {symbols}；解析确认后的入库段） */
  batchAdd: (symbols: string[]) =>
    apiPost<{ symbols: WatchlistEntry[]; added: number }>('/watchlist/batch', { symbols }),
  /** POST /api/watchlist/groups：新建分组（mobile-groups-mgmt 票） */
  createGroup: (name: string, color: string) =>
    apiPost<{ groups: WatchlistGroup[]; group: WatchlistGroup }>('/watchlist/groups', { name, color }),
  /** DELETE /api/watchlist/groups/{id}：删组（成员条目保留、归未分组——DeleteGroupOutcome.entries） */
  deleteGroup: (id: string) =>
    apiDelete<{ groups: WatchlistGroup[]; symbols: WatchlistEntry[] }>(
      `/watchlist/groups/${encodeURIComponent(id)}`,
    ),
  /** GET /api/watchlist/quotes → { quotes: Quote[] }（缓存命中子集；空集 200 不报错） */
  quotes: () => apiGet<{ quotes: Quote[] }>('/watchlist/quotes'),
  /**
   * GET /api/watchlist/enriched?ext_columns=（M145）：自选全量指标行 + 扩展列投影。
   *
   * extColumns 为逗号分隔 `configId.fieldName`；未知 spec 后端 400（显式投影请求
   * fail-closed，区别于 screener 缓存端点的「未知列忽略」），调用方需兜错误。
   */
  enriched: (extColumns?: string) =>
    apiGet<WatchlistEnriched>(
      `/watchlist/enriched${extColumns && extColumns.trim()
        ? `?ext_columns=${encodeURIComponent(extColumns.trim())}`
        : ''}`,
    ),
}

export const klineApi = {
  /** GET /api/kline/daily?symbol=&days= → { symbol, rows: KlineDailyRow[] } */
  daily: (symbol: string, days = 120) =>
    apiGet<{ symbol: string; rows: KlineDailyRow[] }>(
      `/kline/daily?symbol=${encodeURIComponent(symbol)}&days=${days}`,
    ),
  /** GET /api/kline/minute-range?symbol=&days= → 最近 N 个分时交易日（仅本地分区，1 分钟粒度） */
  minuteRange: (symbol: string, days = 10) =>
    apiGet<MinuteRangeResponse>(
      `/kline/minute-range?symbol=${encodeURIComponent(symbol)}&days=${days}`,
    ),
  /** GET /api/kline/instruments/search?q=&limit= → 本地目录 contains 过滤（票19） */
  searchInstruments: (q: string, limit = 20) =>
    apiGet<{ results: InstrumentSearchResult[] }>(
      `/kline/instruments/search?q=${encodeURIComponent(q)}&limit=${limit}`,
    ),
  /** POST /api/kline/instruments/names（体为裸 symbol 数组）→ { names: Record<symbol,name> } */
  names: (symbols: string[]) =>
    apiPost<{ names: Record<string, string> }>('/kline/instruments/names', symbols),
}

/** Quote.pct 与 change_pct 同源双键，任一缺失互为兜底 */
export function quotePct(q: Pick<Quote, 'pct' | 'change_pct'> | undefined): number | null {
  return q?.pct ?? q?.change_pct ?? null
}
