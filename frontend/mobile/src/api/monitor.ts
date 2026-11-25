// 监控提醒 / 告警 / 策略观察端点族（票 M9-03）——类型与调用。
//
// 形状核对来源（后端实测窗口内 8080 不可达，以源码级契约为准）：
//  - monitor-rules / alerts：docs/api-contract §2.7（TSP 风格裸 JSON，无 COLA
//    信封，client.ts 原样返回）；AlertTspController / MonitorTspController。
//  - track/*：TrackController（COLA SingleResponse——client.ts 解包返回 data）
//    + TrackRegistrationExe#vo / TrackObserveQryExe（VO 键逐一核对）。
//  - 实时告警：无 /api/alerts/events 独立端点——strategy_alert 命名事件经全局
//    GET /api/intraday/stream（SseEmitterRegistry 按登录用户定向推送，心跳注释行
//    保活，data = { alerts: AlertEvent[] }，见 api-contract §2.1）。
import { apiGet, request } from './client'

/** 告警实时流 SSE 路径（无独立 /api/alerts/events；告警与行情共用全局流） */
export const ALERT_STREAM_PATH = '/api/intraday/stream'
/** 告警推送事件名（data = { alerts: AlertEvent[] }，按用户定向） */
export const ALERT_SSE_EVENT = 'strategy_alert'

// ───────────────────────────────── monitor-rules（§2.7）

export type MonitorRuleType =
  | 'strategy'
  | 'signal'
  | 'price'
  | 'market'
  | 'ladder'
  | 'sector'
  | 'abnormal'
  | 'volume_delta'
  | 'date'

export type MonitorSeverity = 'info' | 'warn' | 'critical'

export interface MonitorCondition {
  field: string
  op: string
  value?: number | null
}

/** MonitorRule 全形状见 api-contract §2.7；移动端只读消费（CRUD 面在桌面端） */
export interface MonitorRule {
  id: string
  name: string
  enabled: boolean
  type: MonitorRuleType | string
  scope: 'symbols' | 'all' | 'sector' | 'watchlist_group' | string
  symbols?: string[]
  direction?: string
  conditions?: MonitorCondition[]
  logic?: 'and' | 'or' | string
  cooldown_seconds?: number
  severity?: MonitorSeverity | string
  message?: string
  created_at?: string
  runtime_warning?: string
  strategy_id?: string | null
  group_id?: string | null
  sector?: string | null
  asset_type?: string
  webhook_enabled?: boolean
  remind_date?: string | null
  lead_days?: number
  lot_id?: string
  [key: string]: unknown
}

// ───────────────────────────────── alerts（§2.7）

export interface AlertEvent {
  ts: number
  rule_id?: string
  rule_name?: string
  source: string
  type: string
  symbol?: string
  name?: string | null
  message: string
  price?: number | null
  change_pct?: number | null
  signals?: string[]
  severity?: string
  [key: string]: unknown
}

export interface AlertList {
  /** 时间倒序（服务端排序）；total = 本人全部记录数（非过滤计数，TSP 同语义） */
  alerts: AlertEvent[]
  total: number
}

// ───────────────────────────────── track/registrations（TrackController）

export type TrackStatus = 'ACTIVE' | 'PAUSED' | string

/** 参数快照（注册时 fail-closed 校验后整体落库；损坏时 params=null + params_broken） */
export interface TrackParamsSnapshot {
  strategy_ref?: string
  entry_strategies?: string[] | null
  exit_strategies?: string[] | null
  params?: Record<string, unknown> | null
  symbols?: string[] | null
  start_date?: string
  matcher?: Record<string, unknown> | null
  [key: string]: unknown
}

export interface TrackRegistration {
  id: number
  user_id: number
  strategy_ref: string
  status: TrackStatus
  created_at: string
  updated_at: string
  params: TrackParamsSnapshot | null
  params_broken?: boolean
}

/** 净值点（引擎 EquityPoint：date/value/cash/positions/exposure，升序） */
export interface TrackEquityPoint {
  date: string
  value: number
  cash?: number | null
  positions?: number | null
  exposure?: number | null
  [key: string]: unknown
}

export interface TrackEquity {
  registration_id: number
  points: TrackEquityPoint[]
}

export interface TrackPosition {
  symbol?: string
  entry_date?: string
  shares?: number
  [key: string]: unknown
}

/** 当前持仓 = 最新一日记账快照；无记账 → as_of=null / positions=[] / equity=null */
export interface TrackPositions {
  registration_id: number
  as_of: string | null
  positions: TrackPosition[]
  equity: TrackEquityPoint | null
  positions_count: number
}

export interface TrackSignal {
  id: number
  registration_id: number
  trade_date: string
  symbol: string
  direction: string
  detail: Record<string, unknown>
  [key: string]: unknown
}

export interface TrackSignals {
  registration_id: number
  signals: TrackSignal[]
}

// ───────────────────────────────── 调用

function query(params?: Record<string, string | number | undefined>): string {
  if (!params) return ''
  const qs = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && String(value).length > 0) qs.set(key, String(value))
  }
  const raw = qs.toString()
  return raw ? `?${raw}` : ''
}

// ───────────────────────────────── options（M15-P1：条件编辑器枚举面）

/** {key,label} 通用选项（threshold_fields / builtin_signals / custom_signals 同形） */
export interface MonitorFieldOption {
  key: string
  label: string
}

/** GET /options 投影（M15-P1 编辑器枚举唯一合法源） */
export interface MonitorOptions {
  threshold_fields: MonitorFieldOption[]
  builtin_signals: MonitorFieldOption[]
  custom_signals: MonitorFieldOption[]
  operators: string[]
  types: Record<string, string>
  scopes: Record<string, string>
  [key: string]: unknown
}

/** POST /test-ladder 响应（ladder Dev 演练求值：不落库不推送） */
export interface LadderTestResult {
  ok: boolean
  as_of: string | null
  sealed_count: number
  triggered: Array<Record<string, unknown>>
  not_triggered: Array<Record<string, unknown>>
}

export const monitorApi = {
  /** GET /api/monitor-rules → {rules}（仅本人，created_at 倒序） */
  listRules: () => apiGet<{ rules: MonitorRule[] }>('/monitor-rules'),
  /** 全量 upsert（POST 即保存；新建与编辑同一入口，M15-P1）。
   *  参类型放宽 id 可选——新建规则后端分配 id，前端不带。 */
  saveRule: (rule: Omit<MonitorRule, 'id'> & { id?: string }) =>
    request<{ ok: boolean; rule: MonitorRule }>('/monitor-rules', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(rule),
    }),
  deleteRule: (id: string) =>
    request<{ ok: boolean }>(`/monitor-rules/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  /** GET /options（类型/范围/操作符/候选字段/信号列枚举——编辑器唯一合法源） */
  options: () => apiGet<MonitorOptions>('/monitor-rules/options'),
  /**
   * POST /test-ladder（M15-P2，ladder 类型专用）：Dev 演练求值——不落库不推送
   * 不 SSE，返回当前数据下的命中预览。非 ladder 规则体后端如实拒绝。
   */
  testLadder: (rule: MonitorRule) =>
    request<LadderTestResult>('/monitor-rules/test-ladder', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(rule),
    }),
  /**
   * POST /trigger-ladder（M15-P2，ladder 类型专用）：真实触发全链——落 alerts
   * + SSE strategy_alert + MONITOR_HIT 外推；无命中后端如实拒绝（404 形状）。
   */
  triggerLadder: (rule: MonitorRule) =>
    request<{ ok: boolean; events: Array<Record<string, unknown>>; summary: Array<Record<string, unknown>> }>(
      '/monitor-rules/trigger-ladder',
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(rule),
      },
    ),
  /**
   * GET /api/alerts（days 护栏 [1,365] 缺省 7；limit [1,5000] 缺省 5000；时间倒序）
   *
   * extColumns（M143 后端 / M144 移动端）：逗号分隔 `configId.fieldName` → 每条
   * 告警附 `configId__fieldName` 键（后端显示轨取最新分区；坏 spec/未知字段静默
   * 跳过，故前端无需防御性校验）。
   */
  listAlerts: (params?: {
    days?: number
    limit?: number
    source?: string
    type?: string
    extColumns?: string
  }) =>
    apiGet<AlertList>(
      `/alerts${query({
        days: params?.days,
        limit: params?.limit,
        source: params?.source,
        type: params?.type,
        ext_columns: params?.extColumns,
      })}`,
    ),
}

export const trackApi = {
  /** GET /api/track/registrations → 注册 VO 列表（仅本人，id 升序） */
  listRegistrations: () => apiGet<TrackRegistration[]>('/track/registrations'),
  /** 单条注册 VO（跨用户/不存在 → 400 TRACK-006） */
  getRegistration: (id: number) => apiGet<TrackRegistration>(`/track/registrations/${id}`),
  /** 净值序列（升序；from/to 为 ISO 日期，省略=全区间） */
  equity: (id: number) => apiGet<TrackEquity>(`/track/registrations/${id}/equity`),
  /** 当前持仓快照（最新一日记账） */
  positions: (id: number) => apiGet<TrackPositions>(`/track/registrations/${id}/positions`),
  /** 信号流水（日期倒序，limit 服务端截断） */
  signals: (id: number, limit?: number) =>
    apiGet<TrackSignals>(`/track/registrations/${id}/signals${query({ limit })}`),
}
