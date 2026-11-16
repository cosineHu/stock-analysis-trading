// 研究 Agent 对话页（票 M6-05）—— extensions 插槽首个对话式页面：
//   左侧会话列表（GET /api/ai/research/sessions + 新建），右侧消息流 + 底部输入框
//  （Enter 发送 / Shift+Enter 换行，IME 组合态不误发）。发起轮次（创建/续轮 POST
//   返回即已异步发起）后以原生 EventSource 消费 GET /sessions/{id}/events（cookie
//   同源自动携带）：
//     text_delta            → 当前助手消息增量追加；
//     thinking_delta        → 「思考过程」折叠块（默认收起，可展开）；
//     tool_call / tool_result_delta / tool_result → 工具卡片（工具名 + 结果区，
//                             注意 SSE 不透传参数增量，args 仅历史回放有）；
//     run_backtest          → 累计 tool_result_delta 解析 JSON：status==='succeeded'
//                             且有 run_id → run card（策略/区间/核心指标），点击深链
//                             /backtest?run={run_id}；非 succeeded 显示错误文本；
//                             解析失败显示原始文本折叠；
//     confirm_required      → HITL 确认/拒绝按钮：决策回传 POST /sessions/{id}/confirm
//                             （checkpoint §十九）发起续轮，以返回 turn 重开 SSE；
//     done / error          → 终态：done 记 tokens 页脚并落助手消息；error 红字落流。
//
// **SSE 断线语义（对齐后端泵 ResearchTspControllerPump）**：事件 id 单调递增，
//   重连（含 EventSource 自动重连回放）按 lastEventId 去重；从头回放跨越旧轮次时
//   以旧轮 done/error（turn ≠ 本轮）为边界重置累积器；无 turn 字段的合成 done
//   {replayed:true} 仅表示「已追平缓冲」，忽略并等待自动重连取增量。error 名与
//   传输层错误共用通道：有 data 才是后端 error 事件，无 data 走有界重连（超限本地
//   红字终态，backtestTask.ts 同款约定）。
// 数据走 ./api.ts（解包 COLA 失败信封）；错误边界由 ExtensionBoundary 天然隔离。
// 投研角色（票 M8-04）：输入区角色下拉（六项中文标签）随 create body.role_id 发送
//  （缺省「默认」neutral；仅新会话生效——角色随会话固定，会话中下拉禁用）；页头
//  显示当前会话角色徽标（历史会话读详情 role_id）。
import { useEffect, useRef, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Bot, ChevronRight, Loader2, Plus, RefreshCw, ShieldCheck, Wrench } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { cn } from '@/lib/cn'
import { cnDateTimeFromUtc } from '@/lib/format'
import { AiResearchApiError, aiResearchApi, aiResearchQK } from './api'
import Markdown from './Markdown'

const SESSION_LIMIT = 20
/** SSE 传输层断开后最多自动重连次数，超过则本地终态（backtestTask.ts 同值） */
const MAX_RECONNECT_ATTEMPTS = 5

/** 投研角色（票 M8-04）：id = 后端 ResearchRoles 枚举六值，label 供下拉与页头徽标 */
const RESEARCH_ROLES: Array<{ id: string; label: string; hint: string }> = [
  { id: 'neutral', label: '默认', hint: '通用研究助手（现行默认行为）' },
  { id: 'value', label: '价值投资', hint: '基本面 / 估值 / 安全边际 / 长周期视角' },
  { id: 'momentum', label: '短线情绪', hint: '连板梯队 / 竞价风向 / 量价动能 / 纪律止损' },
  { id: 'risk', label: '风控审查', hint: '仓位 / 回撤 / 流动性 / 事件风险清单' },
  { id: 'industry', label: '产业研究', hint: '产业链上下游 / 景气度 / 竞争格局' },
  { id: 'macro', label: '宏观', hint: '利率汇率流动性 / 政策面 / 跨市场联动' },
]

/** 角色 id → 中文标签（null/未知回落「默认」，历史 NULL 行同款） */
function roleLabel(id: string | null | undefined): string {
  return RESEARCH_ROLES.find(r => r.id === id)?.label ?? '默认'
}

const SSE_EVENT_NAMES = [
  'text_start',
  'text_delta',
  'thinking_delta',
  'tool_call',
  'tool_result_delta',
  'tool_result',
  'confirm_required',
  'done',
  'error',
] as const

type SseEventName = (typeof SSE_EVENT_NAMES)[number]

/** 统一错误文案：COLA errCode 附注 + 兜底（ai-daily 同款） */
function errText(err: unknown): string {
  if (err instanceof AiResearchApiError) {
    return err.code ? `${err.message}（${err.code}）` : err.message
  }
  return err instanceof Error ? err.message : String(err)
}

/** ISO 时刻 → 本地可读（YYYY-MM-DD HH:mm） */
function fmtIso(iso: string): string {
  return (cnDateTimeFromUtc(iso) || iso.slice(0, 16).replace('T', ' ')).slice(0, 16)
}

function fmtPct(v: unknown): string {
  return typeof v === 'number' && Number.isFinite(v) ? `${(v * 100).toFixed(2)}%` : '—'
}

function fmtNum(v: unknown): string {
  return typeof v === 'number' && Number.isFinite(v) ? v.toFixed(2) : '—'
}

// ===== 消息视图模型 =====

interface ToolView {
  id: string
  name: string
  /** 原始参数 JSON 文本（仅历史回放有；SSE 不透传参数增量） */
  args: string
  /** 累计的 tool_result_delta 原文 */
  result: string
  state: string | null
}

interface AssistantView {
  content: string
  thinking: string
  tools: ToolView[]
}

/** 落定后的助手消息 = 流式视图 + 终态字段 */
interface AssistantItem extends AssistantView {
  totalTokens: number | null
  /** error 终态红字（SSE error / 发起失败 / 连接中断） */
  error: string | null
}

type ChatItem =
  | { kind: 'user'; key: string; content: string }
  | { kind: 'assistant'; key: string; view: AssistantItem }

function emptyLive(): AssistantView {
  return { content: '', thinking: '', tools: [] }
}

// ===== run card 深链（run_backtest 结果解析） =====

interface BacktestRunPayload {
  strategy_id?: unknown
  symbols?: unknown
  start?: unknown
  end?: unknown
  status?: unknown
  run_id?: unknown
  error?: unknown
  stats?: Record<string, unknown>
}

type RunParseResult =
  | { kind: 'card'; run: BacktestRunPayload }
  | { kind: 'error'; message: string }
  | null

/** 累计结果原文 → 卡片 / 错误文本 / null（尚未可解析或非 JSON：原始文本折叠） */
function parseRunResult(text: string): RunParseResult {
  const t = text.trim()
  if (!t) return null
  try {
    const raw: unknown = JSON.parse(t)
    if (raw && typeof raw === 'object' && !Array.isArray(raw)) {
      const run = raw as BacktestRunPayload
      if (run.status === 'succeeded' && typeof run.run_id === 'string' && run.run_id) {
        return { kind: 'card', run }
      }
      const msg = typeof run.error === 'string' && run.error
        ? run.error
        : `回测未成功（status: ${String(run.status ?? '未知')}）`
      return { kind: 'error', message: msg }
    }
    return null
  } catch {
    return null
  }
}

/** run card：策略/区间（取结果 JSON 内的工具入参回显）+ 核心指标，点击深链回测页 */
function RunResultCard({ run }: { run: BacktestRunPayload }) {
  const navigate = useNavigate()
  const runId = String(run.run_id)
  const stats = run.stats ?? {}
  const symbols = Array.isArray(run.symbols)
    ? run.symbols.filter((s): s is string => typeof s === 'string')
    : []
  const metrics: Array<[string, string]> = [
    ['总收益', fmtPct(stats.total_return)],
    ['年化收益', fmtPct(stats.annual_return)],
    ['最大回撤', fmtPct(stats.max_drawdown)],
    ['夏普', fmtNum(stats.sharpe)],
    ['胜率', fmtPct(stats.win_rate)],
  ]
  return (
    <button
      type="button"
      onClick={() => navigate(`/backtest?run=${encodeURIComponent(runId)}`)}
      className="mt-2 w-full rounded-lg border border-accent/30 bg-accent/5 px-3 py-2 text-left transition-colors hover:border-accent/60 hover:bg-accent/10 cursor-pointer"
    >
      <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-[11px]">
        <span className="inline-flex items-center rounded-full border border-bull/30 bg-bull/10 px-1.5 py-px font-medium text-bull">回测完成</span>
        <span className="font-mono font-medium text-foreground">{String(run.strategy_id ?? '—')}</span>
        <span className="font-mono text-muted">{String(run.start ?? '—')} ~ {String(run.end ?? '—')}</span>
        <span className="text-muted">{symbols.length > 0 ? `${symbols.length} 只标的` : ''}</span>
      </div>
      <div className="mt-1.5 grid grid-cols-3 gap-1.5 sm:grid-cols-5">
        {metrics.map(([label, value]) => (
          <div key={label} className="rounded-md border border-border/60 bg-surface/60 px-1.5 py-1">
            <div className="text-[9px] text-muted">{label}</div>
            <div className="mt-0.5 truncate font-mono text-[11px] font-semibold text-foreground" title={value}>{value}</div>
          </div>
        ))}
      </div>
      <div className="mt-1.5 truncate text-[10px] text-muted">
        点击查看回测详情（run_id: {runId}）→
      </div>
    </button>
  )
}

// ===== 消息子件 =====

function ThinkingBlock({ text }: { text: string }) {
  const [open, setOpen] = useState(false)
  if (!text.trim()) return null
  return (
    <div className="rounded-lg border border-border/60 bg-elevated/40">
      <button
        type="button"
        onClick={() => setOpen(o => !o)}
        className="flex w-full items-center gap-1 px-2.5 py-1.5 text-[11px] text-muted hover:text-secondary cursor-pointer"
      >
        <ChevronRight className={cn('h-3 w-3 transition-transform', open && 'rotate-90')} />
        思考过程
      </button>
      {open && (
        <div className="whitespace-pre-wrap break-words border-t border-border/40 px-2.5 py-2 text-[11px] leading-relaxed text-muted">
          {text}
        </div>
      )}
    </div>
  )
}

function ToolStateBadge({ state }: { state: string }) {
  const ok = /succ|ok|complet/i.test(state)
  const bad = /err|fail|abort|cancel/i.test(state)
  return (
    <span
      className={cn(
        'inline-flex whitespace-nowrap rounded-full border px-1.5 py-px text-[10px] font-medium',
        ok && 'border-bull/30 bg-bull/10 text-bull',
        bad && 'border-bear/30 bg-bear/10 text-bear',
        !ok && !bad && 'border-border bg-elevated text-secondary',
      )}
    >
      {ok ? '完成' : bad ? '失败' : state}
    </span>
  )
}

function ToolCallCard({ tool }: { tool: ToolView }) {
  const run = tool.name === 'run_backtest' ? parseRunResult(tool.result) : null
  return (
    <div className="rounded-lg border border-border bg-surface/60">
      <div className="flex flex-wrap items-center gap-2 px-2.5 py-1.5">
        <Wrench className="h-3 w-3 shrink-0 text-muted" />
        <span className="font-mono text-[11px] font-medium text-foreground">{tool.name}</span>
        {tool.state ? (
          <ToolStateBadge state={tool.state} />
        ) : (
          <span className="inline-flex items-center gap-1 text-[10px] text-muted">
            <Loader2 className="h-2.5 w-2.5 animate-spin" />运行中…
          </span>
        )}
      </div>
      {tool.args.trim() && (
        <details className="border-t border-border/40">
          <summary className="cursor-pointer px-2.5 py-1 text-[10px] text-muted hover:text-secondary">参数</summary>
          <pre className="overflow-x-auto whitespace-pre-wrap break-all px-2.5 pb-2 font-mono text-[10px] leading-relaxed text-secondary">{tool.args}</pre>
        </details>
      )}
      {run?.kind === 'card' && <div className="px-2.5 pb-2"><RunResultCard run={run.run} /></div>}
      {run?.kind === 'error' && (
        <div className="mx-2.5 mb-2 rounded-md border border-danger/30 bg-danger/10 px-2 py-1.5 text-[11px] text-danger">{run.message}</div>
      )}
      {!run && tool.result.trim() && (
        <details className="border-t border-border/40">
          <summary className="cursor-pointer px-2.5 py-1 text-[10px] text-muted hover:text-secondary">结果（原始文本）</summary>
          <pre className="overflow-x-auto whitespace-pre-wrap break-all px-2.5 pb-2 font-mono text-[10px] leading-relaxed text-secondary">{tool.result}</pre>
        </details>
      )}
    </div>
  )
}

/** HITL 确认卡（checkpoint §十九）：决策回传 POST /confirm 发起续轮；新轮事件沿同一缓冲，重开流即接上 */
function ConfirmBanner({
  calls,
  busy,
  decisionError,
  onDecide,
}: {
  calls: Array<{ id: string; name: string }>
  busy: boolean
  decisionError: string | null
  onDecide: (approve: boolean) => void
}) {
  return (
    <div className="rounded-lg border border-warning/30 bg-warning/10 px-2.5 py-2">
      <div className="text-[11px] font-medium text-warning">待人工确认的工具调用（HITL）</div>
      <div className="mt-1 flex flex-wrap gap-1">
        {calls.map(c => (
          <span key={c.id} className="rounded-full border border-border bg-surface px-1.5 py-px font-mono text-[10px] text-secondary">{c.name}</span>
        ))}
      </div>
      {decisionError && <div className="mt-1.5 text-[11px] text-danger">{decisionError}</div>}
      <div className="mt-1.5 flex gap-1.5">
        <button
          type="button"
          disabled={busy}
          onClick={() => onDecide(true)}
          className="inline-flex h-6 items-center rounded-btn border border-bull/40 bg-bull/10 px-2 text-[11px] text-bull hover:bg-bull/20 cursor-pointer disabled:opacity-50"
        >
          确认执行
        </button>
        <button
          type="button"
          disabled={busy}
          onClick={() => onDecide(false)}
          className="inline-flex h-6 items-center rounded-btn border border-bear/40 bg-bear/10 px-2 text-[11px] text-bear hover:bg-bear/20 cursor-pointer disabled:opacity-50"
        >
          拒绝
        </button>
      </div>
    </div>
  )
}

function AssistantBlock({ view, live }: { view: AssistantItem; live?: boolean }) {
  return (
    <div className="max-w-3xl space-y-2">
      {view.thinking.trim() && <ThinkingBlock text={view.thinking} />}
      {view.tools.map(t => <ToolCallCard key={t.id} tool={t} />)}
      <div className="break-words rounded-xl border border-border bg-surface/60 px-3 py-2.5 text-sm leading-relaxed text-foreground">
        {view.content.trim() ? (
          <Markdown text={view.content} />
        ) : live ? null : (
          <span className="text-muted">（无文本产出）</span>
        )}
        {live && <span className="ml-0.5 inline-block h-3.5 w-1.5 animate-pulse rounded-sm bg-accent align-middle" />}
      </div>
      {view.error && (
        <div className="rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs font-medium text-danger">
          {view.error}
        </div>
      )}
    </div>
  )
}

// ===== 页面 =====

export function AiResearchPage() {
  const queryClient = useQueryClient()

  const [sessionId, setSessionId] = useState<string | null>(null)
  const [keySource, setKeySource] = useState<string | null>(null)
  /** 新会话待选投研角色（票 M8-04；仅 create 生效，角色随会话固定） */
  const [roleId, setRoleId] = useState('neutral')
  /** 当前打开会话的投研角色（页头徽标；null=历史未落列/未开会在话） */
  const [activeRole, setActiveRole] = useState<string | null>(null)
  const [items, setItems] = useState<ChatItem[]>([])
  const [detailError, setDetailError] = useState<string | null>(null)
  const [draft, setDraft] = useState('')
  const [streaming, setStreaming] = useState(false)
  const [live, setLive] = useState<AssistantView | null>(null)
  const [reconnecting, setReconnecting] = useState(false)
  /** HITL 挂起确认（checkpoint §十九）：reply_id + 待裁决工具调用；决策回传后清空 */
  const [confirmReq, setConfirmReq] = useState<{
    replyId: string
    calls: Array<{ id: string; name: string }>
  } | null>(null)
  const [confirmBusy, setConfirmBusy] = useState(false)
  const [confirmError, setConfirmError] = useState<string | null>(null)
  const [footerTokens, setFooterTokens] = useState<number | null>(null)

  // 流式期可变态走 ref（SSE 回调内同步读写，避免闭包旧值）；live 镜像到 state 驱动渲染。
  // streamGenRef = 流世代号：closeStream/新开连接各 +1，过期回调（世代不匹配）一律丢弃
  const sessionIdRef = useRef<string | null>(null)
  const esRef = useRef<EventSource | null>(null)
  const streamGenRef = useRef(0)
  const lastEventIdRef = useRef(0)
  const turnRef = useRef(0)
  const reconnectRef = useRef(0)
  const liveRef = useRef<AssistantView | null>(null)
  const itemSeqRef = useRef(0)
  const bottomRef = useRef<HTMLDivElement | null>(null)

  const listQ = useQuery({
    queryKey: aiResearchQK.list(SESSION_LIMIT),
    queryFn: () => aiResearchApi.list(SESSION_LIMIT),
  })

  // 卸载断流（会话在服务端继续跑完并落库，回来可回看）
  useEffect(() => () => {
    esRef.current?.close()
    esRef.current = null
  }, [])

  // 消息流增长时贴底
  useEffect(() => {
    bottomRef.current?.scrollIntoView({ block: 'end' })
  }, [items, live, detailError])

  const updateLive = (mut: (v: AssistantView) => AssistantView) => {
    const next = mut(liveRef.current ?? emptyLive())
    liveRef.current = next
    setLive(next)
  }

  /** 终态收流：live 落为助手消息、关 SSE、恢复输入 */
  const finishTurn = (view: AssistantItem) => {
    setItems(prev => [...prev, { kind: 'assistant', key: `a-${++itemSeqRef.current}`, view }])
    liveRef.current = null
    setLive(null)
    setStreaming(false)
    setReconnecting(false)
    setConfirmReq(null)
    esRef.current?.close()
    esRef.current = null
  }

  const resetLive = () => {
    liveRef.current = emptyLive()
    setLive(liveRef.current)
    setConfirmReq(null)
  }

  const applySseEvent = (name: SseEventName, payload: Record<string, unknown>, turn: number) => {
    const deltaText = typeof payload.delta === 'string' ? payload.delta : ''
    switch (name) {
      case 'text_start':
        break // 占位事件：live 助手消息已在发起时建立
      case 'text_delta':
        if (deltaText) updateLive(v => ({ ...v, content: v.content + deltaText }))
        break
      case 'thinking_delta':
        if (deltaText) updateLive(v => ({ ...v, thinking: v.thinking + deltaText }))
        break
      case 'tool_call':
      case 'tool_result_delta':
      case 'tool_result': {
        const id = typeof payload.id === 'string' ? payload.id : String(payload.id ?? '')
        if (!id) break
        const toolName = typeof payload.name === 'string' ? payload.name : String(payload.name ?? '')
        updateLive(v => {
          const exists = v.tools.some(t => t.id === id)
          if (!exists) {
            return { ...v, tools: [...v.tools, { id, name: toolName, args: '', result: '', state: null }] }
          }
          return {
            ...v,
            tools: v.tools.map(t => {
              if (t.id !== id) return t
              if (name === 'tool_result_delta') return { ...t, name: toolName || t.name, result: t.result + deltaText }
              if (name === 'tool_result') return { ...t, name: toolName || t.name, state: typeof payload.state === 'string' ? payload.state : String(payload.state ?? '') }
              return { ...t, name: toolName || t.name }
            }),
          }
        })
        break
      }
      case 'confirm_required': {
        const calls = Array.isArray(payload.tool_calls)
          ? (payload.tool_calls as unknown[])
              .filter((c): c is Record<string, unknown> => c != null && typeof c === 'object')
              .map(c => ({ id: String(c.id ?? ''), name: String(c.name ?? '') }))
              .filter(c => c.id !== '' || c.name !== '')
          : []
        if (calls.length > 0) {
          const replyId = typeof payload.reply_id === 'string' ? payload.reply_id : ''
          // reply_id 缺失（合成回放/旧缓冲）→ 不渲染卡：点了也必 404
          if (replyId !== '') setConfirmReq({ replyId, calls })
        }
        break
      }
      case 'done': {
        // 合成 done {replayed:true}（无 turn）：仅表示已追平缓冲，忽略等待自动重连
        const doneTurn = typeof payload.turn === 'number' ? payload.turn : null
        if (doneTurn == null) break
        if (doneTurn !== turn) {
          // 从头回放跨过的旧轮次边界：旧轮增量不属于本轮，重置累积器
          resetLive()
          break
        }
        const tokens = typeof payload.total_tokens === 'number' ? payload.total_tokens : null
        finishTurn({ ...(liveRef.current ?? emptyLive()), totalTokens: tokens, error: null })
        setFooterTokens(tokens)
        void queryClient.invalidateQueries({ queryKey: aiResearchQK.root })
        break
      }
      case 'error': {
        // error 事件恒为服务端终态（泵发后 complete）；turn 0 = 运行时缺席（重启/过期）
        const errTurn = typeof payload.turn === 'number' ? payload.turn : null
        if (errTurn != null && errTurn !== 0 && errTurn !== turn) {
          resetLive()
          break
        }
        const msg = typeof payload.message === 'string' && payload.message ? payload.message : '本轮生成失败'
        finishTurn({ ...(liveRef.current ?? emptyLive()), totalTokens: null, error: msg })
        break
      }
    }
  }

  /** 建立当前轮次的 SSE 连接（原生 EventSource；重连回放按事件 id 去重） */
  const openEvents = (sid: string, turn: number) => {
    esRef.current?.close()
    const gen = ++streamGenRef.current
    lastEventIdRef.current = 0
    reconnectRef.current = 0
    const es = new EventSource(`/api/ai/research/sessions/${sid}/events`)
    esRef.current = es
    const alive = () => streamGenRef.current === gen && esRef.current === es
    es.onopen = () => {
      if (!alive()) return
      reconnectRef.current = 0
      setReconnecting(false)
    }
    for (const name of SSE_EVENT_NAMES) {
      es.addEventListener(name, (e: MessageEvent) => {
        if (!alive()) return
        // 名为 error 的事件与传输层错误共用通道：无 data = 传输层断开，交给 onerror
        if (name === 'error' && !e.data) return
        reconnectRef.current = 0
        setReconnecting(false)
        // 事件 id 单调递增：断线重连（Last-Event-ID 自动回放）按 id 去重
        const eid = Number(e.lastEventId)
        if (Number.isFinite(eid) && eid > 0) {
          if (eid <= lastEventIdRef.current) return
          lastEventIdRef.current = eid
        }
        let payload: Record<string, unknown> = {}
        if (e.data) {
          try {
            payload = JSON.parse(e.data) as Record<string, unknown>
          } catch { /* 载荷非 JSON：按空对象容错 */ }
        }
        applySseEvent(name, payload, turn)
      })
    }
    es.onerror = () => {
      if (!alive()) return
      if (es.readyState === EventSource.CLOSED) {
        // 连接被判定失败（服务不可达/会话失效），浏览器不再重试 → 本地红字终态
        finishTurn({ ...(liveRef.current ?? emptyLive()), totalTokens: null, error: 'SSE 连接失败（服务不可达或会话已失效），本轮终止' })
        return
      }
      // 自动重连中（CONNECTING）：有界放弃，避免 loading 永挂
      reconnectRef.current += 1
      setReconnecting(true)
      if (reconnectRef.current > MAX_RECONNECT_ATTEMPTS) {
        finishTurn({ ...(liveRef.current ?? emptyLive()), totalTokens: null, error: '连接中断（多次重连失败），本轮终止' })
      }
    }
  }

  /** 关闭本地流视图（切换会话/新建时；服务端轮次继续跑完并落库） */
  const closeStream = () => {
    streamGenRef.current += 1 // 使在途回调/在途 POST 全部失效
    esRef.current?.close()
    esRef.current = null
    liveRef.current = null
    setLive(null)
    setStreaming(false)
    setReconnecting(false)
    setConfirmReq(null)
  }

  const send = async () => {
    const text = draft.trim()
    if (!text || streaming) return
    setDraft('')
    const userKey = `u-${++itemSeqRef.current}`
    setItems(prev => [...prev, { kind: 'user', key: userKey, content: text }])
    setStreaming(true)
    setFooterTokens(null)
    setConfirmReq(null)
    liveRef.current = emptyLive()
    setLive(emptyLive())
    const baseSid = sessionIdRef.current
    const genBefore = streamGenRef.current
    try {
      const started = baseSid
        ? await aiResearchApi.continueSession(baseSid, text)
        : await aiResearchApi.createSession(text, undefined, roleId)
      if (genBefore !== streamGenRef.current) return // 等待期间切换会话/新建：放弃本地渲染（服务端继续跑，可回看）
      setKeySource(started.key_source)
      setActiveRole(started.role_id)
      sessionIdRef.current = started.id
      setSessionId(started.id)
      turnRef.current = started.turn
      openEvents(started.id, started.turn)
      void queryClient.invalidateQueries({ queryKey: aiResearchQK.root })
    } catch (err) {
      if (genBefore !== streamGenRef.current) return
      // 回滚乐观用户气泡 + 红字落流
      setItems(prev => prev.filter(it => it.key !== userKey))
      setItems(prev => [...prev, {
        kind: 'assistant',
        key: `a-${++itemSeqRef.current}`,
        view: { content: '', thinking: '', tools: [], totalTokens: null, error: `发起失败：${errText(err)}` },
      }])
      liveRef.current = null
      setLive(null)
      setStreaming(false)
    }
  }

  /** HITL 决策回传（checkpoint §十九）：POST /confirm 发起续轮，以返回 turn 重开 SSE */
  const decide = async (approve: boolean) => {
    const sid = sessionIdRef.current
    if (!sid || !confirmReq || confirmBusy) return
    setConfirmBusy(true)
    setConfirmError(null)
    const genBefore = streamGenRef.current
    try {
      const started = await aiResearchApi.confirmDecision(sid, confirmReq.replyId, approve)
      if (genBefore !== streamGenRef.current) return // 等待期间切换会话：放弃本地渲染
      setConfirmReq(null)
      liveRef.current = emptyLive()
      setLive(emptyLive())
      setStreaming(true)
      setFooterTokens(null)
      turnRef.current = started.turn
      openEvents(started.id, started.turn)
      void queryClient.invalidateQueries({ queryKey: aiResearchQK.root })
    } catch (err) {
      setConfirmError(errText(err))
    } finally {
      setConfirmBusy(false)
    }
  }

  const selectSession = async (id: string) => {
    closeStream()
    sessionIdRef.current = id
    setSessionId(id)
    setItems([])
    setKeySource(null)
    setActiveRole(null)
    setFooterTokens(null)
    setDetailError(null)
    try {
      const d = await aiResearchApi.detail(id)
      if (sessionIdRef.current !== id) return
      setKeySource(d.session.key_source)
      setActiveRole(d.session.role_id)
      setItems(d.messages.map(m => m.role === 'user'
        ? { kind: 'user' as const, key: `h-${m.id}`, content: m.content ?? '' }
        : {
            kind: 'assistant' as const,
            key: `h-${m.id}`,
            view: {
              content: m.content ?? '',
              thinking: '', // 思考过程不落库，历史仅回放正文与工具轨迹
              tools: (m.tool_calls ?? []).map(tc => ({
                id: tc.id,
                name: tc.name,
                args: tc.args ?? '',
                result: '', // 工具结果不落库：历史工具卡片无 run card（深链仅来自流式）
                state: tc.state ?? null,
              })),
              totalTokens: m.total_tokens,
              error: null, // 失败轮已以「（本轮生成失败：…）」正文落库，如实展示
            },
          }))
      const lastAssistant = [...d.messages].reverse().find(m => m.role === 'assistant')
      setFooterTokens(lastAssistant?.total_tokens ?? null)
    } catch (err) {
      if (sessionIdRef.current !== id) return
      setDetailError(errText(err))
    }
  }

  const newSession = () => {
    closeStream()
    sessionIdRef.current = null
    setSessionId(null)
    setItems([])
    setKeySource(null)
    setActiveRole(null)
    setFooterTokens(null)
    setDetailError(null)
  }

  const listItems = listQ.data?.items ?? []
  const showEmptyHero = items.length === 0 && !streaming && sessionId == null && detailError == null

  return (
    <div className="flex h-full flex-col">
      <PageHeader
        title="研究 Agent"
        subtitle="自然语言研究 → 行情指标 / 选股 / 回测工具调用（会话产物落库，可回看）"
        titleExtra={
          <>
            {sessionId != null && (
              <span
                className="inline-flex items-center gap-1 whitespace-nowrap rounded-full border border-border bg-elevated px-1.5 py-px text-[10px] font-medium text-secondary"
                title="当前会话投研角色（随会话固定）"
              >
                <Bot className="h-3 w-3" />{roleLabel(activeRole)}
              </span>
            )}
            {keySource === 'system' && (
              <span
                className="inline-flex items-center gap-1 whitespace-nowrap rounded-full border border-accent/30 bg-accent/10 px-1.5 py-px text-[10px] font-medium text-accent"
                title="本轮调用走系统密钥通道"
              >
                <ShieldCheck className="h-3 w-3" />系统通道
              </span>
            )}
          </>
        }
        right={
          <button
            type="button"
            onClick={() => listQ.refetch()}
            className="inline-flex h-8 items-center gap-1.5 rounded-btn border border-border px-2.5 text-xs text-secondary hover:bg-elevated hover:text-foreground transition-colors cursor-pointer"
          >
            <RefreshCw className="h-3.5 w-3.5" />刷新
          </button>
        }
      />

      <div className="flex min-h-0 flex-1">
        {/* ── 左侧：会话列表 ─────────────────────────────── */}
        <aside className="hidden w-56 shrink-0 flex-col border-r border-border bg-surface/40 md:flex">
          <div className="p-2">
            <button
              type="button"
              onClick={newSession}
              className="inline-flex h-8 w-full items-center justify-center gap-1.5 rounded-btn border border-border bg-surface text-xs font-medium text-secondary hover:bg-elevated hover:text-foreground transition-colors cursor-pointer"
            >
              <Plus className="h-3.5 w-3.5" />新建会话
            </button>
          </div>
          <div className="min-h-0 flex-1 space-y-1 overflow-y-auto px-2 pb-2">
            {listQ.isLoading ? (
              <div className="px-2 py-6 text-center text-[11px] text-muted">加载中…</div>
            ) : listQ.isError ? (
              <div className="px-2 py-3 text-center text-[11px] text-danger">
                加载失败：{errText(listQ.error)}
                <button
                  type="button"
                  onClick={() => listQ.refetch()}
                  className="mt-1.5 inline-flex h-6 items-center gap-1 rounded-btn border border-border px-1.5 text-[10px] text-secondary hover:bg-elevated cursor-pointer"
                >
                  <RefreshCw className="h-2.5 w-2.5" />重试
                </button>
              </div>
            ) : listItems.length === 0 ? (
              <div className="px-2 py-6 text-center text-[11px] text-muted">暂无会话</div>
            ) : (
              listItems.map(s => (
                <button
                  key={s.id}
                  type="button"
                  onClick={() => void selectSession(s.id)}
                  className={cn(
                    'w-full rounded-btn border px-2.5 py-2 text-left transition-colors cursor-pointer',
                    sessionId === s.id
                      ? 'border-accent/40 bg-accent/10'
                      : 'border-transparent hover:bg-elevated/60',
                  )}
                >
                  <div className="truncate text-xs font-medium text-foreground" title={s.title ?? undefined}>
                    {s.title ?? '未命名会话'}
                  </div>
                  <div className="mt-0.5 text-[10px] text-muted">{fmtIso(s.updated_at)}</div>
                </button>
              ))
            )}
          </div>
        </aside>

        {/* ── 右侧：消息流 + 输入区 ───────────────────────── */}
        <div className="flex min-w-0 flex-1 flex-col">
          <div className="min-h-0 flex-1 overflow-y-auto px-4 py-4">
            {showEmptyHero ? (
              <div className="h-full">
                <EmptyState
                  icon={Bot}
                  title="开始新的研究会话"
                  hint="在下方输入研究问题，例如「回测 ma_golden_cross 在 600519.SH 近一年的表现」。Agent 将按需调用盘后指标、选股快照、回测等工具并给出结论。"
                />
              </div>
            ) : (
              <div className="mx-auto space-y-4">
                {detailError != null && (
                  <div className="flex items-center justify-between gap-3 rounded-lg border border-danger/30 bg-danger/10 px-3 py-2">
                    <span className="min-w-0 truncate text-xs text-danger">历史加载失败：{detailError}</span>
                    <button
                      type="button"
                      onClick={() => sessionIdRef.current != null && void selectSession(sessionIdRef.current)}
                      className="inline-flex h-7 shrink-0 items-center gap-1 rounded-btn border border-border px-2 text-[11px] text-secondary hover:bg-elevated cursor-pointer"
                    >
                      <RefreshCw className="h-3 w-3" />重试
                    </button>
                  </div>
                )}
                {items.length === 0 && !streaming && sessionId != null && detailError == null && (
                  <div className="rounded-xl border border-dashed border-border px-6 py-10 text-center text-xs text-muted">暂无消息</div>
                )}
                {items.map(it => it.kind === 'user' ? (
                  <div key={it.key} className="flex justify-end">
                    <div className="max-w-[85%] whitespace-pre-wrap break-words rounded-xl rounded-br-sm border border-accent/25 bg-accent/10 px-3 py-2 text-sm leading-relaxed text-foreground">
                      {it.content}
                    </div>
                  </div>
                ) : (
                  <div key={it.key} className="space-y-1">
                    <div className="flex items-center gap-1 text-[10px] text-muted">
                      <Bot className="h-3 w-3" />研究 Agent
                    </div>
                    <AssistantBlock view={it.view} />
                  </div>
                ))}
                {/* 流式中的助手消息（发起即建占位，text_delta 增量追加） */}
                {streaming && live != null && (
                  <div className="space-y-1">
                    <div className="flex items-center gap-1 text-[10px] text-muted">
                      <Bot className="h-3 w-3" />研究 Agent
                    </div>
                    <AssistantBlock view={{ ...live, totalTokens: null, error: null }} live />
                    <div className="flex items-center gap-1.5 text-[11px] text-muted">
                      <Loader2 className="h-3 w-3 animate-spin" />
                      {reconnecting ? '连接中断，重试中…' : '研究 Agent 正在处理…'}
                    </div>
                    {confirmReq != null && (
                      <ConfirmBanner
                        calls={confirmReq.calls}
                        busy={confirmBusy}
                        decisionError={confirmError}
                        onDecide={decide}
                      />
                    )}
                  </div>
                )}
                <div ref={bottomRef} />
              </div>
            )}
          </div>

          {/* ── 输入区 + tokens 页脚 ─────────────────────── */}
          <div className="shrink-0 border-t border-border bg-surface/60 px-4 py-3">
            <div className="mx-auto flex max-w-3xl items-end gap-2">
              <select
                value={roleId}
                onChange={e => setRoleId(e.target.value)}
                disabled={streaming || sessionId != null}
                aria-label="投研角色"
                title={sessionId != null ? '投研角色随会话固定（新建会话时可再选择）' : '投研角色（随新会话生效）'}
                className="h-9 shrink-0 cursor-pointer rounded-btn border border-border bg-base px-1.5 text-xs text-secondary focus:border-accent/50 focus:outline-none disabled:cursor-not-allowed disabled:opacity-60"
              >
                {RESEARCH_ROLES.map(r => (
                  <option key={r.id} value={r.id}>{r.label}</option>
                ))}
              </select>
              <textarea
                value={draft}
                onChange={e => setDraft(e.target.value)}
                onKeyDown={e => {
                  // Enter 发送 / Shift+Enter 换行；IME 组合态回车不误发
                  if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                    e.preventDefault()
                    void send()
                  }
                }}
                disabled={streaming}
                rows={2}
                placeholder={streaming ? '本轮进行中，请稍候…' : '输入研究问题，Enter 发送（Shift+Enter 换行）'}
                className="min-h-[46px] flex-1 resize-none rounded-btn border border-border bg-base px-3 py-2 text-sm text-foreground placeholder:text-muted focus:border-accent/50 focus:outline-none disabled:cursor-not-allowed disabled:opacity-60"
              />
              <button
                type="button"
                onClick={() => void send()}
                disabled={streaming || !draft.trim()}
                className="inline-flex h-9 shrink-0 items-center gap-1.5 rounded-btn bg-accent px-3 text-xs font-medium text-white shadow-sm transition-colors hover:bg-accent/90 disabled:cursor-not-allowed disabled:opacity-50 cursor-pointer"
              >
                {streaming ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : null}
                发送
              </button>
            </div>
            <div className="mx-auto mt-1.5 flex max-w-3xl items-center justify-between gap-3 text-[10px] text-muted">
              <span className="truncate">
                {footerTokens != null ? `本轮 tokens: ${footerTokens}` : streaming ? '本轮进行中…' : ''}
              </span>
              <span className="shrink-0">Enter 发送 · Shift+Enter 换行</span>
            </div>
          </div>
        </div>
      </div>
    </div>
  )
}
