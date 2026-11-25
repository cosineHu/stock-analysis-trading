import { useCallback, useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { Button, Dialog, DotLoading, Popup, PullToRefresh, Tabs, Toast } from 'antd-mobile'
import { ALERT_SSE_EVENT, ALERT_STREAM_PATH, monitorApi } from '../api/monitor'
import { extProjections } from '../lib/alertExt'
import { evaluationColumnOptions } from '../api/extdata'
import type {
  AlertEvent,
  LadderTestResult,
  MonitorFieldOption,
  MonitorOptions,
  MonitorRule,
} from '../api/monitor'

// 监控提醒页（票 M9-03 + M15-P1/P2）：规则管理（新建/编辑/启停/删除/ladder
// 测试——M15 前只读 MVP，编辑器窄面只开放 price/signal/ladder/date 四型，
// 其余类型如实提示桌面管理）+ 告警历史（/api/alerts，days/limit 窗口拉取 +
// 客户端增量翻页）+ 实时告警 SSE（全局 /api/intraday/stream 的 strategy_alert
// 事件，断线指数退避重连 + 回前台即时重连，重连成功补拉历史兜断线期增量；
// 新告警插队首行 + Toast 横幅提示）。
//
// 服务端心跳注释行（: heartbeat）+ retry:3000 锚点保活；strategy_alert 无事件 id
// → 无 Last-Event-ID 回放，增量靠「重连成功即补拉 /api/alerts」按 ts 去重合并。
// 历史状态上提页根：tab 切换/卸载不丢实时批。
//
// 编辑器枚举唯一合法源 = GET /monitor-rules/options（types/scopes/operators/
// threshold_fields/builtin_signals/custom_signals）——不硬编码枚举；direction
// 值集按 MonitorRules 校验面（price/signal ∈ up|down，ladder 固定 up，
// date 用默认 entry 不展示）。信号字段（signal_/csg_ 前缀）op 固定 truth、
// 无阈值输入（MonitorRuleFields.isSignalField 同判）。

const FETCH_DAYS = 30
const FETCH_LIMIT = 500
const PAGE_SIZE = 20
const RECONNECT_BASE_MS = 2_000
const RECONNECT_CAP_MS = 60_000

// ───────────────────────────────── 共用小组件

type Tone = 'green' | 'gray' | 'red' | 'amber' | 'sky'

const TONE_CLASS: Record<Tone, string> = {
  green: 'border-emerald-500/30 bg-emerald-500/15 text-emerald-400',
  gray: 'border-slate-500/30 bg-slate-500/15 text-slate-400',
  red: 'border-rose-500/30 bg-rose-500/15 text-rose-400',
  amber: 'border-amber-500/30 bg-amber-500/15 text-amber-400',
  sky: 'border-sky-500/30 bg-sky-500/15 text-sky-400',
}

/** 状态徽标（色语义：运行/触发绿、停用灰、失败红；warn 琥珀、info 蓝补充） */
function Badge({ tone, children }: { tone: Tone; children: ReactNode }) {
  return (
    <span
      className={`inline-flex shrink-0 items-center rounded border px-1.5 py-0.5 text-[10px] leading-none ${TONE_CLASS[tone]}`}
    >
      {children}
    </span>
  )
}

function severityTone(severity?: string): Tone {
  if (severity === 'critical') return 'red'
  if (severity === 'warn') return 'amber'
  return 'sky'
}

const RULE_TYPE_LABEL: Record<string, string> = {
  strategy: '策略',
  signal: '信号',
  price: '价格',
  market: '市场',
  ladder: '梯队',
  sector: '板块',
  abnormal: '异动',
  volume_delta: '量能',
  date: '日期',
}

function fmtTs(ms: number): string {
  const d = new Date(ms)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

function fmtIso(iso?: string | null): string {
  if (!iso) return '—'
  const ms = Date.parse(iso)
  return Number.isFinite(ms) ? fmtTs(ms) : iso
}

function errText(e: unknown): string {
  return e instanceof Error ? e.message : '加载失败'
}

function Card({ children, onClick }: { children: ReactNode; onClick?: () => void }) {
  return (
    <div
      onClick={onClick}
      className={`rounded-xl border border-slate-800 bg-slate-900/60 p-3 ${
        onClick ? 'cursor-pointer active:bg-slate-900' : ''
      }`}
    >
      {children}
    </div>
  )
}

function ErrorCard({ message }: { message: string }) {
  return (
    <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
      {message}（下拉重试）
    </div>
  )
}

// ───────────────────────────────── 实时告警 SSE

type StreamStatus = 'connecting' | 'connected' | 'reconnecting'

/**
 * 订阅 /api/intraday/stream 的 strategy_alert 事件（桌面 useQuoteStream 同款手动
 * 重连式：onerror 主动 close + 指数退避，规避移动端 EventSource 自动重连不可控）。
 * 息屏/切后台后 WebView 可能杀流：visibilitychange 回前台时若已 CLOSED 立即重连。
 * 断线期间的推送无事件 id 回放（registry 不发 id）→ 重连成功回调 onRecovered，
 * 由页面补拉 /api/alerts 兜增量。
 */
function useAlertStream(
  onBatch: (batch: AlertEvent[]) => void,
  onRecovered: () => void,
): StreamStatus {
  const [status, setStatus] = useState<StreamStatus>('connecting')
  const batchRef = useRef(onBatch)
  batchRef.current = onBatch
  const recoveredRef = useRef(onRecovered)
  recoveredRef.current = onRecovered

  useEffect(() => {
    let disposed = false
    let es: EventSource | null = null
    let timer: ReturnType<typeof setTimeout> | undefined
    let fails = 0

    const connect = () => {
      if (disposed) return
      setStatus(fails === 0 ? 'connecting' : 'reconnecting')
      es = new EventSource(ALERT_STREAM_PATH)
      es.onopen = () => {
        const recovered = fails > 0
        fails = 0
        setStatus('connected')
        if (recovered) recoveredRef.current() // 断线重连成功 → 补拉断线期增量
      }
      es.addEventListener(ALERT_SSE_EVENT, (e: Event) => {
        fails = 0
        setStatus('connected')
        try {
          const payload = JSON.parse((e as MessageEvent).data) as { alerts?: AlertEvent[] }
          const batch = Array.isArray(payload.alerts) ? payload.alerts : []
          if (batch.length > 0) batchRef.current(batch)
        } catch {
          /* 载荷非 JSON：容错跳过（桌面端同策略） */
        }
      })
      es.onerror = () => {
        // 传输层断开：主动关闭，走本地指数退避（2s 起、60s 封顶）
        es?.close()
        es = null
        fails += 1
        setStatus('reconnecting')
        const delay = Math.min(RECONNECT_BASE_MS * 2 ** (fails - 1), RECONNECT_CAP_MS)
        timer = setTimeout(connect, delay)
      }
    }
    connect()

    // 息屏被杀流 → 回前台即时重连（不等待退避计时器）
    const onVisible = () => {
      if (disposed || document.visibilityState !== 'visible') return
      if (!es || es.readyState === EventSource.CLOSED) {
        if (timer) {
          clearTimeout(timer)
          timer = undefined
        }
        fails = 0
        connect()
      }
    }
    document.addEventListener('visibilitychange', onVisible)

    return () => {
      disposed = true
      document.removeEventListener('visibilitychange', onVisible)
      if (timer) clearTimeout(timer)
      es?.close()
    }
  }, [])

  return status
}

// ───────────────────────────────── 告警历史 tab（受控视图）

interface HistoryProps {
  alerts: AlertEvent[]
  total: number | null
  visible: number
  loading: boolean
  error: string | null
  onMore: () => void
  /** antd-mobile PullToRefresh onRefresh 要求 Promise 形签名 */
  reload: () => Promise<unknown>
  streamStatus: StreamStatus
  /** 请求的扩展列 spec（非空才渲染投影行——无请求即无键，渲染亦为空） */
  extColumns: string
  onExtColumnsChange: (value: string) => void
}

/**
 * 扩展列投影选择器（M144）：折叠式输入 `configId.fieldName`（逗号分隔多个）。
 * 惰性——默认收起不占屏幕；展开后从扩展表清单拉可选时序表字段填充提示，
 * 拉取失败静默（手输仍可用，主路径不阻断，与选股条件构建器同策略）。
 */
function ExtColumnsPicker({ value, onChange }: { value: string; onChange: (v: string) => void }) {
  const [open, setOpen] = useState(false)
  const [draft, setDraft] = useState(value)
  const [options, setOptions] = useState<string[]>([])

  useEffect(() => {
    if (!open || options.length > 0) return
    void evaluationColumnOptions()
      .then(opts => setOptions(opts.map(o => o.field)))
      .catch(() => setOptions([]))
  }, [open, options.length])

  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/40">
      <button
        type="button"
        onClick={() => setOpen(v => !v)}
        className="flex w-full items-center justify-between px-3 py-2 text-left text-[11px] text-slate-400"
      >
        <span>
          扩展列投影
          {value.trim() ? <span className="ml-1 text-emerald-400">已启用</span> : null}
        </span>
        <span className="text-slate-600">{open ? '收起' : '展开'}</span>
      </button>
      {open && (
        <div className="space-y-2 border-t border-slate-800 px-3 py-2">
          <p className="text-[10px] leading-relaxed text-slate-500">
            输入 <code className="text-slate-400">表id.字段名</code>（逗号分隔多个），
            告警卡片将附该标的的扩展数据（如概念归属/资金流）。取最新分区，缺数据不显示。
          </p>
          <input
            value={draft}
            onChange={e => setDraft(e.target.value)}
            placeholder="concept_snap.所属概念"
            className={inputCls}
          />
          {options.length > 0 && (
            <div className="flex flex-wrap gap-1">
              {options.slice(0, 12).map(opt => (
                <button
                  key={opt}
                  type="button"
                  onClick={() => {
                    const sep = opt.indexOf('__')
                    const spec = sep > 0 ? `${opt.slice(0, sep)}.${opt.slice(sep + 2)}` : opt
                    setDraft(prev => (prev.trim() ? `${prev.trim()},${spec}` : spec))
                  }}
                  className="rounded border border-slate-700 px-1.5 py-0.5 text-[10px] text-slate-400 active:bg-slate-800"
                >
                  {opt}
                </button>
              ))}
            </div>
          )}
          <div className="flex gap-2">
            <Button size="mini" color="primary" onClick={() => onChange(draft.trim())}>
              应用
            </Button>
            <Button
              size="mini"
              onClick={() => {
                setDraft('')
                onChange('')
              }}
            >
              清除
            </Button>
          </div>
        </div>
      )}
    </div>
  )
}

/**
 * 扩展列投影行（M144）：后端 M143 显示轨把 `configId__fieldName` 附在告警事件上，
 * 本组件按 `lib/alertExt` 挑出非契约键渲染成紧凑标签行。缺值/坏键不渲染任何内容
 * （后端已静默跳过，前端同口径不做二次校验）。
 */
function ExtRows({ alert }: { alert: AlertEvent }) {
  const items = extProjections(alert)
  if (items.length === 0) return null
  return (
    <div className="mt-1 flex flex-wrap gap-1">
      {items.map(item => (
        <span
          key={item.key}
          className="rounded border border-slate-700/70 bg-slate-800/40 px-1.5 py-0.5 text-[10px] text-slate-400"
        >
          {item.label}
          <span className="ml-1 text-slate-200">{item.value}</span>
        </span>
      ))}
    </div>
  )
}

function HistoryTab({ alerts, total, visible, loading, error, onMore, reload, streamStatus,
  extColumns, onExtColumnsChange }: HistoryProps) {
  const rest = alerts.length - visible
  return (
    <PullToRefresh onRefresh={reload}>
      <div className="space-y-2">
        <ExtColumnsPicker value={extColumns} onChange={onExtColumnsChange} />
        {loading && alerts.length === 0 && (
          <div className="flex items-center justify-center gap-2 py-8 text-xs text-slate-500">
            <DotLoading color="primary" /> 加载告警…
          </div>
        )}
        {error && <ErrorCard message={error} />}
        {!loading && !error && alerts.length === 0 && (
          <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-6 text-center text-xs text-slate-500">
            近 {FETCH_DAYS} 天无告警 · 实时推送
            {streamStatus === 'connected' ? '已连接，命中即推' : '连接中…'}
          </div>
        )}
        {alerts.slice(0, visible).map(a => (
          <Card key={a.ts}>
            <div className="flex items-start justify-between gap-2">
              <div className="flex min-w-0 flex-wrap items-center gap-1.5">
                <Badge tone={severityTone(a.severity)}>{(a.severity ?? 'info').toUpperCase()}</Badge>
                <span className="truncate text-xs text-slate-500">
                  {a.source}/{a.type}
                </span>
              </div>
              <span className="shrink-0 text-[10px] text-slate-600">{fmtTs(a.ts)}</span>
            </div>
            <div className="mt-1.5 flex items-baseline gap-2">
              {a.symbol && <span className="text-sm font-semibold text-slate-100">{a.symbol}</span>}
              {a.name && <span className="truncate text-xs text-slate-400">{a.name}</span>}
              {typeof a.change_pct === 'number' && (
                <span className={`text-xs ${a.change_pct >= 0 ? 'text-rose-400' : 'text-emerald-400'}`}>
                  {a.change_pct >= 0 ? '+' : ''}
                  {a.change_pct.toFixed(2)}%
                </span>
              )}
            </div>
            <p className="mt-1 line-clamp-2 text-xs text-slate-300">{a.message}</p>
            {extColumns.trim().length > 0 && <ExtRows alert={a} />}
          </Card>
        ))}
        {rest > 0 && (
          <button
            type="button"
            onClick={onMore}
            className="w-full rounded-xl border border-slate-800 bg-slate-900/40 py-2.5 text-xs text-slate-400 active:bg-slate-900"
          >
            加载更多（剩余 {rest} 条）
          </button>
        )}
        {total !== null && total > alerts.length && (
          <p className="pb-1 text-center text-[10px] text-slate-600">
            近 {FETCH_DAYS} 天 {alerts.length} 条 · 历史累计 {total} 条
          </p>
        )}
      </div>
    </PullToRefresh>
  )
}

// ───────────────────────────────── 监控规则 tab（只读 MVP）

// ───────────────────────────────── 规则编辑器（M15-P1）

/** 编辑器开放类型（窄面）：strategy/sector/abnormal/market/volume_delta 类型
 * 字段面复杂（strategy_id/notify_events/sector_targets…），如实提示桌面管理。 */
const EDITABLE_TYPES: ReadonlyArray<{ value: string; label: string }> = [
  { value: 'price', label: '价格/涨跌' },
  { value: 'signal', label: '信号' },
  { value: 'ladder', label: '梯队' },
  { value: 'date', label: '日期提醒' },
]

/** direction 值集按类型（MonitorRules 校验面同源）：price/signal ∈ up|down，
 * ladder 固定 up，date 走后端默认 entry 不下发。 */
function directionChoices(type: string): ReadonlyArray<{ value: string; label: string }> {
  if (type === 'price' || type === 'signal') {
    return [
      { value: 'up', label: '上涨时' },
      { value: 'down', label: '下跌时' },
    ]
  }
  if (type === 'ladder') return [{ value: 'up', label: '上涨时' }]
  return []
}

function isSignalFieldKey(field: string): boolean {
  return field.startsWith('signal_') || field.startsWith('csg_')
}

interface CondDraft {
  field: string
  op: string
  value: string
}

const inputCls =
  'w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200'

function RuleEditorPopup({ open, rule, onClose, onSaved }: {
  /** null = 新建；非 null = 编辑（全量 upsert 原样回存桌面特有字段） */
  rule: MonitorRule | null
  open: boolean
  onClose: () => void
  onSaved: () => Promise<void>
}) {
  const isEdit = rule !== null
  const [opts, setOpts] = useState<MonitorOptions | null>(null)
  const [optsErr, setOptsErr] = useState<string | null>(null)
  const [name, setName] = useState('')
  const [type, setType] = useState('price')
  const [scope, setScope] = useState('symbols')
  const [symbolsText, setSymbolsText] = useState('')
  const [direction, setDirection] = useState('up')
  const [severity, setSeverity] = useState('info')
  const [cooldown, setCooldown] = useState('300')
  const [message, setMessage] = useState('')
  const [webhook, setWebhook] = useState(false)
  const [conds, setConds] = useState<CondDraft[]>([{ field: '', op: '>', value: '' }])
  const [logic, setLogic] = useState<'and' | 'or'>('and')
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState<string | null>(null)

  // 打开时装载枚举 + 回填（每次 open 重置——Popup 卸载语义由父级 key 保证）
  useEffect(() => {
    if (!open) return
    setErr(null)
    setOptsErr(null)
    setName(rule?.name ?? '')
    setType(rule && !EDITABLE_TYPES.some(t => t.value === rule.type) ? '' : rule?.type ?? 'price')
    setScope(rule?.scope ?? 'symbols')
    setSymbolsText((rule?.symbols ?? []).join(','))
    setDirection(rule?.direction ?? 'up')
    setSeverity(typeof rule?.severity === 'string' && rule.severity ? rule.severity : 'info')
    setCooldown(String(rule?.cooldown_seconds ?? 300))
    setMessage(typeof rule?.message === 'string' ? rule.message : '')
    setWebhook(rule?.webhook_enabled === true)
    setConds(
      (rule?.conditions ?? []).length > 0
        ? rule!.conditions!.map(c => ({
            field: String(c.field ?? ''),
            op: String(c.op ?? '>'),
            value: c.value == null ? '' : String(c.value),
          }))
        : [{ field: '', op: '>', value: '' }],
    )
    setLogic(rule?.logic === 'or' ? 'or' : 'and')
    monitorApi
      .options()
      .then(setOpts)
      .catch(e => setOptsErr(errText(e)))
  }, [open, rule])

  const fieldGroups: ReadonlyArray<{ label: string; items: MonitorFieldOption[] }> = opts
    ? [
        { label: '阈值字段', items: opts.threshold_fields },
        { label: '内置信号', items: opts.builtin_signals },
        { label: '自定义信号', items: opts.custom_signals },
      ]
    : []

  const typeSupported = isEdit
    ? rule !== null && EDITABLE_TYPES.some(t => t.value === rule.type)
    : true

  const updateCond = (idx: number, patch: Partial<CondDraft>) => {
    setConds(prev => prev.map((c, i) => (i === idx ? { ...c, ...patch } : c)))
  }

  const submit = async () => {
    if (!name.trim()) {
      setErr('规则名称必填')
      return
    }
    if (conds.some(c => c.field && !isSignalFieldKey(c.field) && c.value === '')) {
      setErr('阈值条件需要填写数值')
      return
    }
    setBusy(true)
    setErr(null)
    try {
      const body: Omit<MonitorRule, 'id'> & { id?: string } = {
        ...(isEdit && rule ? rule : {}),
        name: name.trim(),
        type,
        scope,
        enabled: rule?.enabled ?? true,
        severity,
        cooldown_seconds: Number(cooldown) > 0 ? Number(cooldown) : 300,
        message: message.trim(),
        webhook_enabled: webhook,
        logic: conds.filter(c => c.field).length >= 2 ? logic : 'and',
        conditions: conds
          .filter(c => c.field)
          .map(c =>
            isSignalFieldKey(c.field)
              ? { field: c.field, op: 'truth' }
              : { field: c.field, op: c.op, value: Number(c.value) },
          ),
        ...(scope === 'symbols'
          ? { symbols: symbolsText.split(/[,，\s]+/).filter(Boolean) }
          : {}),
        ...(directionChoices(type).length > 0 ? { direction } : {}),
      }
      await monitorApi.saveRule(body)
      Toast.show({ content: isEdit ? '已保存' : '已创建', duration: 1500 })
      await onSaved()
      onClose()
    } catch (e) {
      setErr(errText(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <Popup
      visible={open}
      onMaskClick={onClose}
      bodyStyle={{
        background: '#0f172a',
        borderTopLeftRadius: 12,
        borderTopRightRadius: 12,
        maxHeight: '85vh',
        overflowY: 'auto',
        padding: 16,
      }}
    >
      <div className="space-y-3 text-xs text-slate-300">
        <div className="flex items-center justify-between">
          <h2 className="text-sm font-semibold text-slate-100">
            {isEdit ? '编辑规则' : '新建规则'}
          </h2>
          <span className="text-[10px] text-slate-500">保存 = 全量 upsert</span>
        </div>

        {isEdit && !typeSupported && (
          <p className="rounded-lg border border-amber-500/30 bg-amber-500/10 p-2 text-amber-300">
            类型「{RULE_TYPE_LABEL[rule?.type ?? ''] ?? rule?.type}」字段面复杂，移动端仅
            开放价格/信号/梯队/日期四型的完整编辑——其余类型请在桌面端管理。
          </p>
        )}

        <label className="block">
          <span className="mb-1 block text-[10px] text-slate-500">规则名称 *</span>
          <input className={inputCls} value={name} onChange={e => setName(e.target.value)} />
        </label>

        <div className="grid grid-cols-2 gap-2">
          <label className="block">
            <span className="mb-1 block text-[10px] text-slate-500">类型</span>
            <select
              className={inputCls}
              value={type}
              disabled={isEdit}
              onChange={e => {
                setType(e.target.value)
                const d = directionChoices(e.target.value)
                if (d.length > 0 && !d.some(x => x.value === direction)) setDirection(d[0].value)
              }}
            >
              {!isEdit && <option value="">选择类型…</option>}
              {EDITABLE_TYPES.map(t => (
                <option key={t.value} value={t.value}>
                  {t.label}
                </option>
              ))}
            </select>
          </label>
          <label className="block">
            <span className="mb-1 block text-[10px] text-slate-500">范围</span>
            <select className={inputCls} value={scope} onChange={e => setScope(e.target.value)}>
              <option value="symbols">指定标的</option>
              <option value="watchlist_group">自选分组</option>
              <option value="all">全市场</option>
              <option value="sector">板块</option>
            </select>
          </label>
        </div>

        {scope === 'symbols' && (
          <label className="block">
            <span className="mb-1 block text-[10px] text-slate-500">标的列表（逗号分隔）</span>
            <input
              className={inputCls}
              value={symbolsText}
              placeholder="600519.SH, 000001.SZ"
              onChange={e => setSymbolsText(e.target.value)}
            />
          </label>
        )}

        {directionChoices(type).length > 0 && (
          <div className="grid grid-cols-2 gap-2">
            <label className="block">
              <span className="mb-1 block text-[10px] text-slate-500">方向</span>
              <select
                className={inputCls}
                value={direction}
                onChange={e => setDirection(e.target.value)}
              >
                {directionChoices(type).map(d => (
                  <option key={d.value} value={d.value}>
                    {d.label}
                  </option>
                ))}
              </select>
            </label>
            <label className="block">
              <span className="mb-1 block text-[10px] text-slate-500">严重度</span>
              <select
                className={inputCls}
                value={severity}
                onChange={e => setSeverity(e.target.value)}
              >
                <option value="info">info</option>
                <option value="warn">warn</option>
                <option value="critical">critical</option>
              </select>
            </label>
          </div>
        )}

        {typeSupported && (
          <>
            <div>
              <div className="mb-1 flex items-center justify-between">
                <span className="text-[10px] text-slate-500">触发条件</span>
                <button
                  type="button"
                  className="text-[10px] text-sky-400"
                  onClick={() => setConds(prev => [...prev, { field: '', op: '>', value: '' }])}
                >
                  + 加条件
                </button>
              </div>
              <div className="space-y-1.5">
                {conds.map((c, i) => (
                  <div key={i} className="flex items-center gap-1">
                    <select
                      className={`${inputCls} min-w-0 flex-1`}
                      value={c.field}
                      onChange={e => {
                        const field = e.target.value
                        updateCond(i, {
                          field,
                          op: isSignalFieldKey(field) ? 'truth' : c.op === 'truth' ? '>' : c.op,
                        })
                      }}
                    >
                      <option value="">选择字段…</option>
                      {fieldGroups.map(g => (
                        <optgroup key={g.label} label={g.label}>
                          {g.items.map(f => (
                            <option key={f.key} value={f.key}>
                              {f.label}
                            </option>
                          ))}
                        </optgroup>
                      ))}
                    </select>
                    {c.field && !isSignalFieldKey(c.field) && (
                      <>
                        <select
                          className={`${inputCls} w-16 shrink-0`}
                          value={c.op}
                          onChange={e => updateCond(i, { op: e.target.value })}
                        >
                          {(opts?.operators ?? ['>']).map(op => (
                            <option key={op} value={op}>
                              {op}
                            </option>
                          ))}
                        </select>
                        <input
                          className={`${inputCls} w-20 shrink-0`}
                          inputMode="decimal"
                          value={c.value}
                          placeholder="数值"
                          onChange={e => updateCond(i, { value: e.target.value })}
                        />
                      </>
                    )}
                    {c.field && isSignalFieldKey(c.field) && (
                      <span className="shrink-0 text-[10px] text-slate-500">为真</span>
                    )}
                    {conds.length > 1 && (
                      <button
                        type="button"
                        className="shrink-0 text-[10px] text-rose-400"
                        onClick={() => setConds(prev => prev.filter((_, j) => j !== i))}
                      >
                        删
                      </button>
                    )}
                  </div>
                ))}
              </div>
              {conds.length >= 2 && (
                <div className="mt-1.5 flex items-center gap-2 text-[10px] text-slate-500">
                  多条件关系：
                  <select
                    className="rounded border border-slate-700 bg-slate-800/60 px-1 py-0.5 text-[10px] text-slate-200"
                    value={logic}
                    onChange={e => setLogic(e.target.value === 'or' ? 'or' : 'and')}
                  >
                    <option value="and">全部满足（AND）</option>
                    <option value="or">任一满足（OR）</option>
                  </select>
                </div>
              )}
            </div>

            <label className="block">
              <span className="mb-1 block text-[10px] text-slate-500">通知模板（可空）</span>
              <input
                className={inputCls}
                value={message}
                placeholder="留空 = 系统默认文案"
                onChange={e => setMessage(e.target.value)}
              />
            </label>

            <div className="grid grid-cols-2 gap-2">
              <label className="block">
                <span className="mb-1 block text-[10px] text-slate-500">冷却（秒）</span>
                <input
                  className={inputCls}
                  inputMode="numeric"
                  value={cooldown}
                  onChange={e => setCooldown(e.target.value)}
                />
              </label>
              <label className="flex items-center gap-2 pt-4">
                <input
                  type="checkbox"
                  checked={webhook}
                  onChange={e => setWebhook(e.target.checked)}
                />
                <span className="text-[10px] text-slate-500">启用 Webhook 外推</span>
              </label>
            </div>
          </>
        )}

        {optsErr && (
          <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-2 text-rose-400">
            枚举装载失败：{optsErr}
          </p>
        )}
        {err && (
          <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-2 text-rose-400">{err}</p>
        )}

        <div className="flex gap-2 pt-1">
          <Button size="small" onClick={onClose} disabled={busy}>
            取消
          </Button>
          <Button
            size="small"
            color="primary"
            loading={busy}
            disabled={!typeSupported}
            onClick={() => void submit()}
          >
            {isEdit ? '保存' : '创建'}
          </Button>
        </div>
      </div>
    </Popup>
  )
}

// ───────────────────────────────── ladder 测试面（M15-P2，ladder 类型专用）

function LadderTestButtons({ rule }: { rule: MonitorRule }) {
  const [testBusy, setTestBusy] = useState(false)
  const [testResult, setTestResult] = useState<LadderTestResult | null>(null)
  const [testErr, setTestErr] = useState<string | null>(null)
  const [confirming, setConfirming] = useState(false)
  const [trigBusy, setTrigBusy] = useState(false)
  const [trigErr, setTrigErr] = useState<string | null>(null)

  const runTest = async () => {
    setTestBusy(true)
    setTestErr(null)
    try {
      setTestResult(await monitorApi.testLadder(rule))
    } catch (e) {
      setTestErr(errText(e))
    } finally {
      setTestBusy(false)
    }
  }

  const runTrigger = async () => {
    setConfirming(false)
    setTrigBusy(true)
    setTrigErr(null)
    try {
      const res = await monitorApi.triggerLadder(rule)
      Toast.show({
        content: `已真实触发 ${res.events?.length ?? 0} 条（含落库与外推）`,
        duration: 2000,
      })
    } catch (e) {
      setTrigErr(errText(e))
    } finally {
      setTrigBusy(false)
    }
  }

  return (
    <div className="space-y-2">
      <div className="flex gap-2">
        <Button size="small" fill="outline" loading={testBusy} onClick={() => void runTest()}>
          模拟命中
        </Button>
        <Button
          size="small"
          color="warning"
          fill="outline"
          loading={trigBusy}
          onClick={() => setConfirming(true)}
        >
          强制触发一次
        </Button>
      </div>
      <p className="text-[10px] leading-relaxed text-slate-600">
        模拟命中：当前数据下求值预览，不落库不推送；强制触发：走真实发布链
        （落 alerts + SSE + 外推），二次确认后执行。
      </p>
      {testErr && (
        <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-2 text-rose-400">
          {testErr}
        </p>
      )}
      {testResult && (
        <div className="rounded-lg border border-sky-500/30 bg-sky-500/5 p-2">
          <p className="text-[10px] text-sky-300">
            求值时点 {testResult.as_of ?? '—'} · 封板数 {testResult.sealed_count}
          </p>
          <p className="mt-1 text-[10px] text-slate-400">
            命中 {testResult.triggered?.length ?? 0} · 未命中{' '}
            {testResult.not_triggered?.length ?? 0}
          </p>
          {(testResult.triggered ?? []).slice(0, 5).map((t, i) => (
            <p key={i} className="mt-0.5 truncate text-[10px] text-emerald-400">
              · {String(t.symbol ?? '')} {String(t.name ?? '')} {String(t.detail ?? '')}
            </p>
          ))}
        </div>
      )}
      {trigErr && (
        <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-2 text-rose-400">
          触发失败：{trigErr}
        </p>
      )}
      <Dialog
        visible={confirming}
        content="强制触发会走真实发布链（落库 + 推送 + 外推）。确认执行？"
        closeOnAction
        onClose={() => setConfirming(false)}
        actions={[
          { key: 'cancel', text: '取消' },
          { key: 'confirm', text: '确认触发', danger: true, onClick: () => void runTrigger() },
        ]}
      />
    </div>
  )
}

function RuleDetailPopup({ rule, onClose, onToggled, onDeleted, onEdit }: {
  rule: MonitorRule | null
  onClose: () => void
  onToggled: (rule: MonitorRule) => Promise<void>
  onDeleted: (rule: MonitorRule) => Promise<void>
  onEdit: (rule: MonitorRule) => void
}) {
  const [busy, setBusy] = useState(false)
  const [opErr, setOpErr] = useState<string | null>(null)
  if (!rule) return <Popup visible={false} onClose={onClose} />

  const conditions = rule?.conditions ?? []
  return (
    <Popup
      visible={rule !== null}
      onMaskClick={onClose}
      bodyStyle={{
        background: '#0f172a',
        borderTopLeftRadius: 12,
        borderTopRightRadius: 12,
        maxHeight: '80vh',
        overflowY: 'auto',
        padding: 16,
      }}
    >
      {rule && (
        <div className="space-y-3 text-xs text-slate-300">
          <div className="flex items-center justify-between gap-2">
            <h2 className="text-sm font-semibold text-slate-100">{rule.name}</h2>
            <Badge tone={rule.enabled ? 'green' : 'gray'}>{rule.enabled ? '运行中' : '已停用'}</Badge>
          </div>
          {rule.runtime_warning && (
            <p className="rounded border border-amber-500/30 bg-amber-500/10 p-2 text-amber-300">
              运行时警告：{rule.runtime_warning}
            </p>
          )}
          <dl className="space-y-1.5">
            {(
              [
                ['类型', RULE_TYPE_LABEL[rule.type] ?? String(rule.type)],
                ['范围', rule.scope === 'symbols' ? `自选 ${rule.symbols?.length ?? 0} 只` : String(rule.scope)],
                ['方向', rule.direction ?? '—'],
                ['严重度', rule.severity ?? 'info'],
                ['冷却', `${rule.cooldown_seconds ?? 0}s`],
                [
                  '条件',
                  conditions.length > 0
                    ? conditions.map(c => `${c.field} ${c.op} ${c.value ?? ''}`).join(` ${rule.logic ?? 'and'} `)
                    : '—',
                ],
                ['通知模板', rule.message || '—'],
                ['Webhook', rule.webhook_enabled ? '已启用' : '未启用'],
                ['创建于', fmtIso(rule.created_at)],
              ] as const
            ).map(([label, value]) => (
              <div key={label} className="flex gap-2">
                <dt className="w-16 shrink-0 text-slate-500">{label}</dt>
                <dd className="min-w-0 break-words text-slate-300">{value}</dd>
              </div>
            ))}
          </dl>
          {opErr && <p className="rounded border border-rose-500/30 bg-rose-500/10 p-2 text-rose-400">{opErr}</p>}
          {rule.type === 'ladder' && <LadderTestButtons rule={rule} />}
          <div className="flex gap-2 pt-1">
            <Button
              size="small"
              fill="outline"
              onClick={() => onEdit(rule)}
            >
              编辑
            </Button>
            <Button
              size="small"
              color={rule.enabled ? 'warning' : 'primary'}
              loading={busy}
              onClick={async () => {
                setBusy(true)
                setOpErr(null)
                try {
                  await onToggled(rule)
                  onClose()
                } catch (e) {
                  setOpErr(e instanceof Error ? e.message : '操作失败')
                } finally {
                  setBusy(false)
                }
              }}
            >
              {rule.enabled ? '停用' : '启用'}
            </Button>
            <Button
              size="small"
              color="danger"
              fill="outline"
              loading={busy}
              onClick={async () => {
                setBusy(true)
                setOpErr(null)
                try {
                  await onDeleted(rule)
                  onClose()
                } catch (e) {
                  setOpErr(e instanceof Error ? e.message : '删除失败')
                } finally {
                  setBusy(false)
                }
              }}
            >
              删除
            </Button>
          </div>
        </div>
      )}
    </Popup>
  )
}

function RulesTab() {
  const [rules, setRules] = useState<MonitorRule[]>([])
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  const [detail, setDetail] = useState<MonitorRule | null>(null)
  const [editorOpen, setEditorOpen] = useState(false)
  const [editing, setEditing] = useState<MonitorRule | null>(null)

  const load = useCallback(async () => {
    setLoading(true)
    setError(null)
    try {
      setRules((await monitorApi.listRules()).rules)
    } catch (e) {
      setError(errText(e))
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  return (
    <>
      <PullToRefresh onRefresh={load}>
        <div className="space-y-2">
          <button
            type="button"
            onClick={() => {
              setEditing(null)
              setEditorOpen(true)
            }}
            className="w-full rounded-xl border border-dashed border-slate-700 bg-slate-900/40 py-2.5 text-xs text-sky-400 active:bg-slate-800/60"
          >
            + 新建规则（价格/信号/梯队/日期）
          </button>
          {loading && rules.length === 0 && (
            <div className="flex items-center justify-center gap-2 py-8 text-xs text-slate-500">
              <DotLoading color="primary" /> 加载规则…
            </div>
          )}
          {error && <ErrorCard message={error} />}
          {!loading && !error && rules.length === 0 && (
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-6 text-center text-xs text-slate-500">
              暂无监控规则 · 点上方新建，或桌面端配置后同步查看
            </div>
          )}
          {rules.map(rule => (
            <Card key={rule.id} onClick={() => setDetail(rule)}>
              <div className="flex items-center justify-between gap-2">
                <span className="truncate text-sm font-medium text-slate-100">{rule.name}</span>
                <Badge tone={rule.enabled ? 'green' : 'gray'}>{rule.enabled ? '运行中' : '已停用'}</Badge>
              </div>
              <div className="mt-1.5 flex flex-wrap items-center gap-1.5">
                <Badge tone="sky">{RULE_TYPE_LABEL[rule.type] ?? String(rule.type)}</Badge>
                <Badge tone={severityTone(rule.severity)}>{rule.severity ?? 'info'}</Badge>
                {rule.scope === 'symbols' && (rule.symbols?.length ?? 0) > 0 && (
                  <span className="text-[10px] text-slate-500">{rule.symbols?.join('、')}</span>
                )}
                {rule.scope !== 'symbols' && <span className="text-[10px] text-slate-500">{rule.scope}</span>}
              </div>
              {rule.runtime_warning && (
                <p className="mt-1.5 truncate text-[10px] text-amber-400">
                  运行时警告：{rule.runtime_warning}
                </p>
              )}
              <p className="mt-1 text-[10px] text-slate-600">创建于 {fmtIso(rule.created_at)} · 点按看详情</p>
            </Card>
          ))}
        </div>
      </PullToRefresh>
      <RuleDetailPopup
        rule={detail}
        onClose={() => setDetail(null)}
        onToggled={async rule => {
          await monitorApi.saveRule({ ...rule, enabled: !rule.enabled })
          Toast.show({ content: rule.enabled ? '已停用' : '已启用', duration: 1500 })
          await load()
        }}
        onDeleted={async rule => {
          await monitorApi.deleteRule(rule.id)
          Toast.show({ content: '已删除', duration: 1500 })
          await load()
        }}
        onEdit={rule => {
          setDetail(null)
          setEditing(rule)
          setEditorOpen(true)
        }}
      />
      {/* antd-mobile Popup 的 display 由内部 active 驱动：外部直接改 visible=false
          不触发退场（等内部 close 流程）——组件级卸载对齐详情 Popup 既有模式 */}
      {editorOpen && (
        <RuleEditorPopup
          open
          rule={editing}
          onClose={() => setEditorOpen(false)}
          onSaved={load}
        />
      )}
    </>
  )
}

// ───────────────────────────────── 页根：历史状态 + SSE 常驻 + 双 tab

export default function AlertsPage() {
  // 告警历史状态上提：SSE 批合并不受 tab 懒挂载影响
  const [alerts, setAlerts] = useState<AlertEvent[]>([])
  const [total, setTotal] = useState<number | null>(null)
  const [visible, setVisible] = useState(PAGE_SIZE)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  const [liveCount, setLiveCount] = useState(0)
  const seenRef = useRef<Set<number>>(new Set())
  // 扩展列投影 spec（M144）：空 = 不请求（后端零开销，卡片不渲染投影行）
  const [extColumns, setExtColumns] = useState('')

  const reload = useCallback(async () => {
    setLoading(true)
    setError(null)
    try {
      const body = await monitorApi.listAlerts({
        days: FETCH_DAYS,
        limit: FETCH_LIMIT,
        extColumns: extColumns.trim() || undefined,
      })
      seenRef.current = new Set(body.alerts.map(a => a.ts))
      setAlerts(body.alerts)
      setTotal(body.total)
      setVisible(PAGE_SIZE)
    } catch (e) {
      setError(errText(e))
    } finally {
      setLoading(false)
    }
  }, [extColumns])

  useEffect(() => {
    void reload()
  }, [reload])

  // 实时批合并：按 ts 去重后插队首行（批内显式按 ts 降序稳序）
  const handleBatch = useCallback((batch: AlertEvent[]) => {
    const fresh = batch
      .filter(a => a && typeof a.ts === 'number' && !seenRef.current.has(a.ts))
      .sort((x, y) => y.ts - x.ts)
    if (fresh.length === 0) return
    for (const a of fresh) seenRef.current.add(a.ts)
    setAlerts(prev => [...fresh, ...prev])
    setVisible(v => v + fresh.length)
    setLiveCount(n => n + fresh.length)
    const top = fresh[0]
    Toast.clear()
    Toast.show({
      content: `新告警 · ${top.symbol ?? top.rule_name ?? ''} ${top.message}`.trim(),
      position: 'top',
      duration: 2500,
    })
  }, [])

  // 断线期推送无回放：重连成功补拉历史兜增量（按 ts 去重天然幂等）
  const handleRecovered = useCallback(() => {
    void reload()
  }, [reload])

  const status = useAlertStream(handleBatch, handleRecovered)

  return (
    <div>
      <div className="mb-2 flex items-center gap-2 text-xs text-slate-400">
        <span
          className={`inline-block size-1.5 rounded-full ${
            status === 'connected'
              ? 'bg-emerald-400'
              : status === 'connecting'
                ? 'bg-sky-400'
                : 'bg-amber-400'
          }`}
        />
        {status === 'connected' ? '实时推送已连接' : status === 'connecting' ? '连接实时推送…' : '推送断开，重连中…'}
        {liveCount > 0 && <span className="text-emerald-400">· 实时 +{liveCount}</span>}
      </div>
      <Tabs defaultActiveKey="history">
        <Tabs.Tab title="告警历史" key="history">
          <HistoryTab
            alerts={alerts}
            total={total}
            visible={visible}
            loading={loading}
            error={error}
            onMore={() => setVisible(v => v + PAGE_SIZE)}
            reload={reload}
            streamStatus={status}
            extColumns={extColumns}
            onExtColumnsChange={setExtColumns}
          />
        </Tabs.Tab>
        <Tabs.Tab title="监控规则" key="rules">
          <RulesTab />
        </Tabs.Tab>
      </Tabs>
    </div>
  )
}
