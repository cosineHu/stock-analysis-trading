import { useCallback, useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { Button, DotLoading, Popup, PullToRefresh, Tabs, Toast } from 'antd-mobile'
import { ALERT_SSE_EVENT, ALERT_STREAM_PATH, monitorApi } from '../api/monitor'
import type { AlertEvent, MonitorRule } from '../api/monitor'

// 监控提醒页（票 M9-03）：规则列表（只读 MVP，CRUD 完整面在桌面端）+ 告警历史
// （/api/alerts，days/limit 窗口拉取 + 客户端增量翻页）+ 实时告警 SSE（全局
// /api/intraday/stream 的 strategy_alert 事件，断线指数退避重连 + 回前台即时重连，
// 重连成功补拉历史兜断线期增量；新告警插队首行 + Toast 横幅提示）。
//
// 服务端心跳注释行（: heartbeat）+ retry:3000 锚点保活；strategy_alert 无事件 id
// → 无 Last-Event-ID 回放，增量靠「重连成功即补拉 /api/alerts」按 ts 去重合并。
// 历史状态上提页根：tab 切换/卸载不丢实时批。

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
}

function HistoryTab({ alerts, total, visible, loading, error, onMore, reload, streamStatus }: HistoryProps) {
  const rest = alerts.length - visible
  return (
    <PullToRefresh onRefresh={reload}>
      <div className="space-y-2">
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

function RuleDetailPopup({ rule, onClose, onToggled, onDeleted }: {
  rule: MonitorRule | null
  onClose: () => void
  onToggled: (rule: MonitorRule) => Promise<void>
  onDeleted: (rule: MonitorRule) => Promise<void>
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
          <div className="flex gap-2 pt-1">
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
          {loading && rules.length === 0 && (
            <div className="flex items-center justify-center gap-2 py-8 text-xs text-slate-500">
              <DotLoading color="primary" /> 加载规则…
            </div>
          )}
          {error && <ErrorCard message={error} />}
          {!loading && !error && rules.length === 0 && (
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-6 text-center text-xs text-slate-500">
              暂无监控规则 · 请在桌面端管理后同步查看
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
      />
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

  const reload = useCallback(async () => {
    setLoading(true)
    setError(null)
    try {
      const body = await monitorApi.listAlerts({ days: FETCH_DAYS, limit: FETCH_LIMIT })
      seenRef.current = new Set(body.alerts.map(a => a.ts))
      setAlerts(body.alerts)
      setTotal(body.total)
      setVisible(PAGE_SIZE)
    } catch (e) {
      setError(errText(e))
    } finally {
      setLoading(false)
    }
  }, [])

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
          />
        </Tabs.Tab>
        <Tabs.Tab title="监控规则" key="rules">
          <RulesTab />
        </Tabs.Tab>
      </Tabs>
    </div>
  )
}
