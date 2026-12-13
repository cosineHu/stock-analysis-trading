// Agent 对话页（票 04）—— /m/research（有壳非 tab）。桌面先例：external/.../ai-research/AiResearchPage.tsx
// （逐功能对照移动化）：会话切换 + 消息流 + 底部输入（Enter/按钮发送，IME 组合态不误发）。
// 发起轮次（创建/续轮 POST 返回即已异步发起）后以 authenticated fetch SSE 消费
// GET /api/ai/research/sessions/{id}/events（共享 transport 处理 cookie/Bearer/刷新）：
//   text_delta            → 当前助手消息增量追加；
//   thinking_delta        → 「思考过程」折叠块（默认收起，可展开）；
//   tool_call / tool_result_delta / tool_result → 工具卡片（工具名 + 结果折叠；
//                           SSE 不透传参数增量，args 仅历史回放有）；
//   run_backtest          → 累计 tool_result_delta 解析 JSON：succeeded 且有 run_id →
//                           紧凑指标卡（移动端无回测路由，不做深链，见文件尾偏离注）；
//   confirm_required      → HITL 确认/拒绝按钮：裁决真实回传 POST /sessions/{id}/confirm
//                           （后端重放挂起 ToolUseBlock 续轮），随后以返回 turn 重开
//                           SSE。原「点击仅置本地态」的空载实现 2026-11-18 收口；
//   done / error          → 终态：done 记 tokens 页脚并落助手消息；error 红字落流。
//
// **SSE 断线语义**：数字 wire id 作为 Last-Event-ID 游标，严格单调推进并丢弃重复/过期帧；
//   有游标续传时保留已展示累积器，仅处理游标之后事件。旧兼容端点无 wire id 时，
//   重连从头回放并重置累积器。旧轮 done/error（turn ≠ 本轮）仍为轮次边界；终态回放
//   （done {replayed:true}）也必须收流。EOF/网络异常有界重连，HTTP 错误不重试；
//   卸载/终态 abort 本地读取。
//
// 移动简化（票面指定）：桌面左侧会话列表 → 顶部下拉选会话 + 新建按钮；投研角色下拉
// （六项）随 create body.role_id 发送（缺省 neutral；仅新会话生效——角色随会话固定，
// 会话中下拉禁用），页头徽标显示当前会话角色/密钥通道。
import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Archive, Bot, Loader2, Plus, RefreshCw, ShieldCheck, Wrench } from 'lucide-react'
import Markdown from '../components/Markdown'
import SaveSnapshotDialog from '../components/SaveSnapshotDialog'
import type { SnapshotPrefill } from '../components/SaveSnapshotDialog'
import { aiApi, aiQK, type ResearchSessionItem } from '../api/ai'
import { ApiError } from '../api/client'
import { readSseStream } from '../api/sseStream'

const SESSION_LIMIT = 20
/** SSE 传输层断开后最多自动重连次数，超过则本地终态（桌面同值） */
const MAX_RECONNECT_ATTEMPTS = 5

/** 投研角色（票 M8-04 上游）：id = 后端 ResearchRoles 枚举六值，label 供下拉与徽标 */
const RESEARCH_ROLES: Array<{ id: string; label: string }> = [
  { id: 'neutral', label: '默认' },
  { id: 'value', label: '价值投资' },
  { id: 'momentum', label: '短线情绪' },
  { id: 'risk', label: '风控审查' },
  { id: 'industry', label: '产业研究' },
  { id: 'macro', label: '宏观' },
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

/** 统一错误文案：COLA errCode 附注 + 兜底 */
function errText(err: unknown): string {
  if (err instanceof Error) {
    const code = (err as { code?: string }).code
    return code ? `${err.message}（${code}）` : err.message
  }
  return String(err)
}

/** ISO 时刻 → 本地可读（MM-DD HH:mm，移动窄屏省略年份） */
function fmtIso(iso: string): string {
  return iso.slice(5, 16).replace('T', ' ')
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

// ===== run_backtest 结果解析（紧凑卡；移动端无 /backtest 路由 → 不深链） =====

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

/** 紧凑回测结果卡：策略/区间 + 核心指标（无深链，run_id 随注） */
function RunResultCard({ run }: { run: BacktestRunPayload }) {
  const stats = run.stats ?? {}
  const metrics: Array<[string, string]> = [
    ['总收益', fmtPct(stats.total_return)],
    ['年化', fmtPct(stats.annual_return)],
    ['回撤', fmtPct(stats.max_drawdown)],
    ['夏普', fmtNum(stats.sharpe)],
    ['胜率', fmtPct(stats.win_rate)],
  ]
  return (
    <div className="mt-2 rounded-lg border border-emerald-500/30 bg-emerald-500/5 px-2.5 py-2">
      <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-[10px]">
        <span className="inline-flex whitespace-nowrap rounded-full border border-emerald-500/40 bg-emerald-500/10 px-1.5 py-px font-medium text-emerald-300">回测完成</span>
        <span className="font-mono font-medium text-slate-200">{String(run.strategy_id ?? '—')}</span>
        <span className="font-mono text-slate-400">{String(run.start ?? '—')} ~ {String(run.end ?? '—')}</span>
      </div>
      <div className="mt-1.5 grid grid-cols-5 gap-1">
        {metrics.map(([label, value]) => (
          <div key={label} className="rounded-md border border-slate-800 bg-slate-900/60 px-1 py-1">
            <div className="text-[9px] text-slate-500">{label}</div>
            <div className="mt-0.5 truncate font-mono text-[10px] font-semibold text-slate-200">{value}</div>
          </div>
        ))}
      </div>
      <div className="mt-1 truncate text-[9px] text-slate-500">run_id: {String(run.run_id)}</div>
    </div>
  )
}

// ===== 消息子件 =====

function ToolStateBadge({ state }: { state: string }) {
  const ok = /succ|ok|complet/i.test(state)
  const bad = /err|fail|abort|cancel/i.test(state)
  return (
    <span
      className={`inline-flex whitespace-nowrap rounded-full border px-1.5 py-px text-[10px] font-medium ${
        ok
          ? 'border-emerald-500/40 bg-emerald-500/10 text-emerald-300'
          : bad
            ? 'border-rose-500/40 bg-rose-500/10 text-rose-300'
            : 'border-slate-700 bg-slate-800 text-slate-300'
      }`}
    >
      {ok ? '完成' : bad ? '失败' : state}
    </span>
  )
}

function ToolCallCard({ tool }: { tool: ToolView }) {
  const run = tool.name === 'run_backtest' ? parseRunResult(tool.result) : null
  return (
    <div className="rounded-lg border border-slate-800 bg-slate-900/60">
      <div className="flex flex-wrap items-center gap-2 px-2.5 py-1.5">
        <Wrench className="h-3 w-3 shrink-0 text-slate-500" />
        <span className="font-mono text-[11px] font-medium text-slate-200">{tool.name}</span>
        {tool.state ? (
          <ToolStateBadge state={tool.state} />
        ) : (
          <span className="inline-flex items-center gap-1 text-[10px] text-slate-500">
            <Loader2 className="h-2.5 w-2.5 animate-spin" />运行中…
          </span>
        )}
      </div>
      {tool.args.trim() && (
        <details className="border-t border-slate-800/70">
          <summary className="cursor-pointer px-2.5 py-1 text-[10px] text-slate-500">参数</summary>
          <pre className="overflow-x-auto whitespace-pre-wrap break-all px-2.5 pb-2 font-mono text-[10px] leading-relaxed text-slate-400">{tool.args}</pre>
        </details>
      )}
      {run?.kind === 'card' && <div className="px-2.5 pb-2"><RunResultCard run={run.run} /></div>}
      {run?.kind === 'error' && (
        <div className="mx-2.5 mb-2 rounded-md border border-rose-500/30 bg-rose-500/10 px-2 py-1.5 text-[11px] text-rose-300">{run.message}</div>
      )}
      {!run && tool.result.trim() && (
        <details className="border-t border-slate-800/70">
          <summary className="cursor-pointer px-2.5 py-1 text-[10px] text-slate-500">结果（原始文本）</summary>
          <pre className="overflow-x-auto whitespace-pre-wrap break-all px-2.5 pb-2 font-mono text-[10px] leading-relaxed text-slate-400">{tool.result}</pre>
        </details>
      )}
    </div>
  )
}

/**
 * HITL 确认横幅：把 agent 挂起的工具调用裁决真实回传后端
 * （POST /sessions/{id}/confirm → 续轮重放挂起 ToolUseBlock → 新轮事件沿
 * 同一 SSE 缓冲追加）。此前是「点击仅置本地态」的空载实现——按钮点了没
 * 反应，用户只能看着轮次停在待确认（2026-11-18 收口）。裁决后由父组件
 * 重开事件流，本组件置 loading 防重复提交。
 */
function ConfirmBanner({ calls, onDecide }: {
  calls: Array<{ id: string; name: string }>
  onDecide: (approve: boolean) => Promise<void>
}) {
  const [decision, setDecision] = useState<'confirmed' | 'rejected' | null>(null)
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const decide = async (approve: boolean) => {
    if (submitting) return
    setSubmitting(true)
    setError(null)
    try {
      await onDecide(approve)
      setDecision(approve ? 'confirmed' : 'rejected')
    } catch (e) {
      setError(errText(e))
    } finally {
      setSubmitting(false)
    }
  }
  return (
    <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-2.5 py-2">
      <div className="text-[11px] font-medium text-amber-300">待人工确认的工具调用（HITL）</div>
      <div className="mt-1 flex flex-wrap gap-1">
        {calls.map(c => (
          <span key={c.id} className="rounded-full border border-slate-700 bg-slate-900 px-1.5 py-px font-mono text-[10px] text-slate-300">{c.name}</span>
        ))}
      </div>
      {decision == null ? (
        <div className="mt-1.5 flex gap-1.5">
          <button
            type="button"
            disabled={submitting}
            onClick={() => void decide(true)}
            className="inline-flex h-6 items-center rounded-md border border-emerald-500/40 bg-emerald-500/10 px-2 text-[11px] text-emerald-300 cursor-pointer disabled:opacity-50"
          >
            {submitting ? '提交中…' : '确认执行'}
          </button>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void decide(false)}
            className="inline-flex h-6 items-center rounded-md border border-rose-500/40 bg-rose-500/10 px-2 text-[11px] text-rose-300 cursor-pointer disabled:opacity-50"
          >
            拒绝
          </button>
        </div>
      ) : (
        <div className="mt-1.5 text-[11px] text-slate-400">
          {decision === 'confirmed' ? '已确认，继续执行中…' : '已拒绝，agent 将据此继续'}
        </div>
      )}
      {error && <div className="mt-1 text-[10px] text-rose-400">{error}（可刷新会话回看结果）</div>}
    </div>
  )
}

/** 助手消息块：思考折叠 + 工具卡 + 正文气泡（max-w-[85%]）+ 终态红字；非流式且有正文 → 存档按钮 */
function AssistantBlock({ view, live, onArchive }: { view: AssistantItem; live?: boolean; onArchive?: (content: string) => void }) {
  return (
    <div className="max-w-[85%] space-y-1.5">
      {view.thinking.trim() && (
        <details className="rounded-lg border border-slate-800 bg-slate-900/40">
          <summary className="cursor-pointer px-2.5 py-1.5 text-[11px] text-slate-500">思考过程</summary>
          <div className="whitespace-pre-wrap break-words border-t border-slate-800/70 px-2.5 py-2 text-[11px] leading-relaxed text-slate-400">
            {view.thinking}
          </div>
        </details>
      )}
      {view.tools.map(t => <ToolCallCard key={t.id} tool={t} />)}
      <div className="break-words rounded-xl rounded-tl-sm border border-slate-800 bg-slate-900/60 px-3 py-2.5 text-sm leading-relaxed text-slate-100">
        {view.content.trim() ? (
          // 研究产出为 markdown——结构化渲染（原「无 markdown 依赖」偏离由用户反馈收口）
          <Markdown>{view.content}</Markdown>
        ) : live ? null : (
          <span className="text-slate-500">（无文本产出）</span>
        )}
        {live && <span className="ml-0.5 inline-block h-3.5 w-1 animate-pulse rounded-sm bg-sky-400 align-middle" />}
      </div>
      {view.error && (
        <div className="rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-xs font-medium text-rose-300">
          {view.error}
        </div>
      )}
      {onArchive && !live && view.content.trim() && (
        <button
          type="button"
          onClick={() => onArchive(view.content)}
          className="flex items-center gap-1 text-[10px] text-slate-600 active:text-slate-400"
        >
          <Archive className="h-3 w-3" /> 存为研究快照
        </button>
      )}
    </div>
  )
}

// ===== 页面 =====

export default function ResearchPage() {
  const queryClient = useQueryClient()

  const [sessionId, setSessionId] = useState<string | null>(null)
  /** 新会话待选投研角色（仅 create 生效，角色随会话固定） */
  const [roleId, setRoleId] = useState('neutral')
  /** 当前打开会话的投研角色（页头徽标；null=新会话未发起） */
  const [activeRole, setActiveRole] = useState<string | null>(null)
  const [keySource, setKeySource] = useState<string | null>(null)
  const [items, setItems] = useState<ChatItem[]>([])
  const [detailError, setDetailError] = useState<string | null>(null)
  const [draft, setDraft] = useState('')
  const [streaming, setStreaming] = useState(false)
  const [live, setLive] = useState<AssistantView | null>(null)
  const [reconnecting, setReconnecting] = useState(false)
  // HITL 待确认：reply_id（决策回传的凭据）+ 挂起调用清单（徽章展示）
  const [confirmCalls, setConfirmCalls] = useState<{
    replyId: string
    calls: Array<{ id: string; name: string }>
  } | null>(null)
  const [footerTokens, setFooterTokens] = useState<number | null>(null)
  const [snapshot, setSnapshot] = useState<SnapshotPrefill | null>(null)

  /** 当前会话标题（listQ 内查找；新会话/未找到 → 空串——快照标题可留空） */
  const sessionTitle = () =>
    listQ.data?.items.find(x => x.id === sessionIdRef.current)?.title ?? ''

  // 流式期可变态走 ref（SSE 回调内同步读写，避免闭包旧值）；live 镜像到 state 驱动渲染。
  // streamGenRef = 流世代号：closeStream/新开连接各 +1，过期回调（世代不匹配）一律丢弃。
  const sessionIdRef = useRef<string | null>(null)
  const abortRef = useRef<AbortController | null>(null)
  const streamGenRef = useRef(0)
  const turnRef = useRef(0)
  const lastEventIdRef = useRef(0)
  const liveRef = useRef<AssistantView | null>(null)
  const itemSeqRef = useRef(0)
  const bottomRef = useRef<HTMLDivElement | null>(null)

  const listQ = useQuery({
    queryKey: aiQK.sessions(SESSION_LIMIT),
    queryFn: () => aiApi.sessions(SESSION_LIMIT),
  })

  // 卸载断流（会话在服务端继续跑完并落库，回来可回看）
  useEffect(() => () => {
    streamGenRef.current++
    abortRef.current?.abort()
    abortRef.current = null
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
    // confirmCalls 不清：confirm_required 之后服务端以 done 收尾本轮，此时待确认
    // 横幅恰恰必须留在屏幕上等人工裁决（清掉＝用户永远看不到可点的卡）。
    // 真实清理点在决策提交后（decide）与切会话（closeStream/send 起头）。
    abortRef.current?.abort()
    abortRef.current = null
  }

  const resetLive = () => {
    liveRef.current = emptyLive()
    setLive(liveRef.current)
    setConfirmCalls(null)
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
        const replyId = typeof payload.reply_id === 'string' ? payload.reply_id : ''
        const calls = Array.isArray(payload.tool_calls)
          ? (payload.tool_calls as unknown[])
              .filter((c): c is Record<string, unknown> => c != null && typeof c === 'object')
              .map(c => ({ id: String(c.id ?? ''), name: String(c.name ?? '') }))
              .filter(c => c.id !== '' || c.name !== '')
          : []
        // 无 reply_id 无法回传决策（后端按 replyId 原子取走挂起项）——不渲染死按钮
        if (calls.length > 0 && replyId) setConfirmCalls({ replyId, calls })
        break
      }
      case 'done': {
        // 服务端终态补发帧不携 turn，但 replayed=true 明确表示缓冲已终态，必须收流。
        const doneTurn = typeof payload.turn === 'number' ? payload.turn : null
        if (doneTurn == null) {
          if (payload.replayed === true) {
            finishTurn({ ...(liveRef.current ?? emptyLive()), totalTokens: null, error: null })
            void queryClient.invalidateQueries({ queryKey: aiQK.root })
          }
          break
        }
        if (doneTurn !== turn) {
          // 从头回放跨过的旧轮次边界：旧轮增量不属于本轮，重置累积器
          resetLive()
          break
        }
        const tokens = typeof payload.total_tokens === 'number' ? payload.total_tokens : null
        finishTurn({ ...(liveRef.current ?? emptyLive()), totalTokens: tokens, error: null })
        setFooterTokens(tokens)
        void queryClient.invalidateQueries({ queryKey: aiQK.root })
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

  /** 认证 fetch SSE；数字 wire id 续传，本轮累计最多重试五次。 */
  const openEvents = (sid: string, turn: number) => {
    abortRef.current?.abort()
    const gen = ++streamGenRef.current
    const controller = new AbortController()
    abortRef.current = controller
    const alive = () => streamGenRef.current === gen && abortRef.current === controller && !controller.signal.aborted
    const path = `/api/ai/research/sessions/${sid}/events`
    void (async () => {
      let retries = 0
      while (alive()) {
        // 无 wire id 的兼容端点会从头回放；仅在确认此连接走兼容面后重建累积器。
        let firstEvent = true
        const headers = lastEventIdRef.current > 0
          ? { 'Last-Event-ID': String(lastEventIdRef.current) }
          : undefined
        try {
          for await (const frame of readSseStream(path, {
            signal: controller.signal,
            ...(headers ? { headers } : {}),
          }, {
            onOpen: () => { if (alive()) setReconnecting(false) },
          })) {
            if (!alive()) return
            let payload: Record<string, unknown> = {}
            try {
              const parsed: unknown = JSON.parse(frame.data)
              if (parsed != null && typeof parsed === 'object' && !Array.isArray(parsed)) {
                payload = parsed as Record<string, unknown>
              }
            } catch { /* 非 JSON 载荷按空对象处理 */ }
            const terminalEvent = frame.event === 'done' || frame.event === 'error'
            const terminalReplay = frame.event === 'done' && payload.replayed === true
            const id = frame.id && /^[1-9][0-9]*$/.test(frame.id) ? Number(frame.id) : NaN
            if (Number.isSafeInteger(id) && id > 0) {
              if (id <= lastEventIdRef.current && !terminalEvent) continue
              if (id > lastEventIdRef.current) lastEventIdRef.current = id
            } else if (retries > 0 && firstEvent && !terminalEvent && !terminalReplay) {
              // 无 wire id 的旧端点按从头回放处理；不保留半截累积器或伪造游标。
              resetLive()
              lastEventIdRef.current = 0
            }
            firstEvent = false
            if (!(SSE_EVENT_NAMES as readonly string[]).includes(frame.event)) continue
            // error 是业务帧；网络失败只通过 generator 抛错，不再共用事件通道。
            if (frame.event === 'error' && !frame.data) continue
            applySseEvent(frame.event as SseEventName, payload, turn)
            if (!alive()) return // done/error 已 abort；不要再读下一帧。
          }
        } catch (error){
          if (!alive()) return
          // 认证/HTTP 错误已经由 transport 做过刷新与最终判定，不能当 EOF 重放。
          if (error instanceof ApiError && error.status != null) {
            finishTurn({ ...(liveRef.current ?? emptyLive()), totalTokens: null, error: errText(error) })
            return
          }
        }
        if (!alive()) return
        if (retries >= MAX_RECONNECT_ATTEMPTS) {
          finishTurn({ ...(liveRef.current ?? emptyLive()), totalTokens: null, error: '连接中断（多次重连失败），本轮终止' })
          return
        }
        retries++ // onOpen/业务帧都不清零，避免连上即断流的无限回放。
        setReconnecting(true)
        await new Promise<void>(resolve => {
          const done = () => {
            clearTimeout(timer)
            controller.signal.removeEventListener('abort', done)
            resolve()
          }
          const timer = setTimeout(done, Math.min(250 * retries, 1000))
          controller.signal.addEventListener('abort', done, { once: true })
        })
      }
    })()
  }

  /** 关闭本地流视图（切换会话/新建时；服务端轮次继续跑完并落库） */
  const closeStream = () => {
    streamGenRef.current += 1 // 使在途回调/在途 POST 全部失效
    abortRef.current?.abort()
    abortRef.current = null
    liveRef.current = null
    lastEventIdRef.current = 0
    setLive(null)
    setStreaming(false)
    setReconnecting(false)
    setConfirmCalls(null)
  }

  const send = async () => {
    const text = draft.trim()
    if (!text || streaming) return
    setDraft('')
    const userKey = `u-${++itemSeqRef.current}`
    setItems(prev => [...prev, { kind: 'user', key: userKey, content: text }])
    setStreaming(true)
    setFooterTokens(null)
    setConfirmCalls(null)
    lastEventIdRef.current = 0
    liveRef.current = emptyLive()
    setLive(emptyLive())
    const baseSid = sessionIdRef.current
    const genBefore = streamGenRef.current
    try {
      const started = baseSid
        ? await aiApi.continueSession(baseSid, text)
        : await aiApi.createSession(text, undefined, roleId)
      if (genBefore !== streamGenRef.current) return // 等待期间切换会话/新建：放弃本地渲染（服务端继续跑，可回看）
      setKeySource(started.key_source)
      setActiveRole(started.role_id)
      sessionIdRef.current = started.id
      setSessionId(started.id)
      turnRef.current = started.turn
      openEvents(started.id, started.turn)
      void queryClient.invalidateQueries({ queryKey: aiQK.root })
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

  /**
   * HITL 决策回传：POST confirm → 后端以新轮次重放挂起 ToolUseBlock 并继续执行，
   * 事件沿同一 SSE 缓冲追加。前端收起确认横幅、清空本轮累积器（新轮从零重建），
   * 以返回 turn 重开事件流——否则新轮增量会拼到旧轮气泡里。
   */
  const decide = async (approve: boolean) => {
    const pending = confirmCalls
    const sid = sessionIdRef.current
    if (!pending || !sid) return
    setConfirmCalls(null)
    const genBefore = streamGenRef.current
    const started = await aiApi.confirmAction(sid, pending.replyId, approve)
    if (genBefore !== streamGenRef.current) return // 等待期间切换会话：放弃本地渲染
    lastEventIdRef.current = 0
    liveRef.current = emptyLive()
    setLive(emptyLive())
    setStreaming(true)
    setFooterTokens(null)
    turnRef.current = started.turn
    openEvents(started.id, started.turn)
    void queryClient.invalidateQueries({ queryKey: aiQK.root })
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
      const d = await aiApi.session(id)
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
      // 挂起确认恢复（HITL 决策入口，补记七十九）：confirm_required 是 SSE 事件
      // 不落库，刷新/断线回来后靠 detail 的 pending_confirm 重建横幅——否则用户
      // 只看到「（无文本产出）」的空轮，不知道有个待裁决的工具调用
      if (d.pending_confirm) {
        setConfirmCalls({
          replyId: d.pending_confirm.reply_id,
          calls: d.pending_confirm.tool_calls.map(c => ({ id: c.id, name: c.name })),
        })
      }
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

  const listItems: ResearchSessionItem[] = listQ.data?.items ?? []
  const showEmptyHero = items.length === 0 && !streaming && sessionId == null && detailError == null

  // 布局：根节点消化 MobileShell main 的 px-4/pb-8（-mx-4 -mb-8），自建单列三段
  // （顶部会话切换 / 中部消息滚动 / 底部输入区）——输入区随列贴底（消息区内滚，
  // 视觉等价 fixed 底部；TabBar 自带 safe-area-inset-bottom）。
  return (
    <div className="-mx-4 -mb-8 flex h-full min-h-[70dvh] flex-col px-4 pb-2">
      {/* ── 顶部：会话下拉 + 新建（移动简化，替代桌面左栏） ── */}
      <div className="shrink-0 space-y-1.5 pb-2">
        <div className="flex items-center gap-2">
          <select
            value={sessionId ?? ''}
            onChange={e => {
              const v = e.target.value
              if (v === '') newSession()
              else void selectSession(v)
            }}
            disabled={streaming}
            aria-label="选择会话"
            className="h-9 min-w-0 flex-1 rounded-lg border border-slate-700 bg-slate-900 px-2 text-xs text-slate-200 focus:border-sky-500/60 focus:outline-none disabled:cursor-not-allowed disabled:opacity-60"
          >
            <option value="">新会话（未发起）</option>
            {listItems.map(s => (
              <option key={s.id} value={s.id}>
                {(s.title ?? '未命名会话').slice(0, 24)} · {fmtIso(s.updated_at)}
              </option>
            ))}
          </select>
          <button
            type="button"
            onClick={newSession}
            disabled={streaming}
            className="inline-flex h-9 shrink-0 items-center gap-1 rounded-lg border border-slate-700 px-2.5 text-xs text-slate-300 active:bg-slate-800 disabled:cursor-not-allowed disabled:opacity-60 cursor-pointer"
          >
            <Plus className="h-3.5 w-3.5" />新建
          </button>
          <button
            type="button"
            onClick={() => void listQ.refetch()}
            className="inline-flex h-9 w-9 shrink-0 items-center justify-center rounded-lg border border-slate-700 text-slate-300 active:bg-slate-800 cursor-pointer"
            aria-label="刷新会话列表"
          >
            <RefreshCw className="h-3.5 w-3.5" />
          </button>
        </div>
        {(sessionId != null || keySource === 'system') && (
          <div className="flex items-center gap-1.5 text-[10px] text-slate-500">
            {sessionId != null && (
              <span className="inline-flex items-center gap-0.5 rounded-full border border-slate-700 bg-slate-900 px-1.5 py-px font-medium text-slate-300">
                <Bot className="h-2.5 w-2.5" />{roleLabel(activeRole)}
              </span>
            )}
            {keySource === 'system' && (
              <span className="inline-flex items-center gap-0.5 rounded-full border border-sky-500/30 bg-sky-500/10 px-1.5 py-px font-medium text-sky-300">
                <ShieldCheck className="h-2.5 w-2.5" />系统通道
              </span>
            )}
            <span className="truncate">角色随会话固定 · 历史落库可回看</span>
          </div>
        )}
      </div>

      {/* ── 中部：消息流（内滚） ── */}
      <div className="min-h-0 flex-1 overflow-y-auto">
        {showEmptyHero ? (
          <div className="flex h-full flex-col items-center justify-center px-6 py-10 text-center">
            <Bot className="h-8 w-8 text-slate-600" />
            <p className="mt-3 text-sm font-medium text-slate-300">开始新的研究会话</p>
            <p className="mt-1 text-[11px] leading-relaxed text-slate-500">
              在下方输入研究问题，例如「回测 ma_golden_cross 在 600519.SH 近一年的表现」。
              Agent 将按需调用盘后指标、选股快照、回测等工具并给出结论。
            </p>
          </div>
        ) : (
          <div className="space-y-3 py-1">
            {detailError != null && (
              <div className="flex items-center justify-between gap-3 rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-2">
                <span className="min-w-0 truncate text-xs text-rose-300">历史加载失败：{detailError}</span>
                <button
                  type="button"
                  onClick={() => sessionIdRef.current != null && void selectSession(sessionIdRef.current)}
                  className="inline-flex h-7 shrink-0 items-center gap-1 rounded-md border border-slate-700 px-2 text-[11px] text-slate-300 cursor-pointer"
                >
                  <RefreshCw className="h-3 w-3" />重试
                </button>
              </div>
            )}
            {items.length === 0 && !streaming && sessionId != null && detailError == null && (
              <div className="rounded-xl border border-dashed border-slate-800 px-6 py-10 text-center text-xs text-slate-500">暂无消息</div>
            )}
            {items.map(it => it.kind === 'user' ? (
              <div key={it.key} className="flex justify-end">
                <div className="max-w-[85%] whitespace-pre-wrap break-words rounded-xl rounded-br-sm border border-sky-500/25 bg-sky-500/10 px-3 py-2 text-sm leading-relaxed text-slate-100">
                  {it.content}
                </div>
              </div>
            ) : (
              <div key={it.key} className="space-y-1">
                <div className="flex items-center gap-1 text-[10px] text-slate-500">
                  <Bot className="h-3 w-3" />研究 Agent
                </div>
                <AssistantBlock
                  view={it.view}
                  onArchive={content => setSnapshot({
                    source: 'research',
                    subject: '',
                    title: sessionTitle() || '',
                    conclusion: content,
                    // 证据自动采集：本轮工具轨迹（有名字的）→ 证据条，cap 8
                    evidence: it.view.tools
                      .filter(t => t.name)
                      .slice(-8)
                      .map(t => ({ kind: 'tool', ref: `${t.name}${t.state ? '·' + t.state : ''}`.slice(0, 80) })),
                  })}
                />
              </div>
            ))}
            <SaveSnapshotDialog prefill={snapshot} onClose={() => setSnapshot(null)} />
            {/* 流式中的助手消息（发起即建占位，text_delta 增量追加） */}
            {streaming && live != null && (
              <div className="space-y-1">
                <div className="flex items-center gap-1 text-[10px] text-slate-500">
                  <Bot className="h-3 w-3" />研究 Agent
                </div>
                <AssistantBlock view={{ ...live, totalTokens: null, error: null }} live />
                {/* 待确认时服务端本轮已收尾（等人工裁决），不该再显示「处理中」的假进度 */}
                {confirmCalls == null && (
                  <div className="flex items-center gap-1.5 text-[11px] text-slate-500">
                    <Loader2 className="h-3 w-3 animate-spin" />
                    {reconnecting ? '连接中断，重试中…' : '研究 Agent 正在处理…'}
                  </div>
                )}
              </div>
            )}
            {/* 待确认横幅独立于流式块：confirm_required 后服务端本轮即以 done 收尾
                （streaming=false、live 清空），横幅若挂流式块内会随轮次结束一起消失
                ——2026-11-18 GUI 实证：轮次结束显示「（无文本产出）」而确认卡不见。 */}
            {confirmCalls != null && (
              <ConfirmBanner calls={confirmCalls.calls} onDecide={decide} />
            )}
            <div ref={bottomRef} />
          </div>
        )}
      </div>

      {/* ── 底部：输入区 + tokens 页脚（贴底；TabBar 自带 safe-area） ── */}
      <div className="mt-2 shrink-0 border-t border-slate-800 pt-2">
        <div className="flex items-end gap-2">
          <select
            value={roleId}
            onChange={e => setRoleId(e.target.value)}
            disabled={streaming || sessionId != null}
            aria-label="投研角色"
            title={sessionId != null ? '投研角色随会话固定（新建会话时可再选择）' : '投研角色（随新会话生效）'}
            className="h-10 w-20 shrink-0 rounded-lg border border-slate-700 bg-slate-900 px-1 text-xs text-slate-300 focus:border-sky-500/60 focus:outline-none disabled:cursor-not-allowed disabled:opacity-60"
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
            placeholder={streaming ? '本轮进行中，请稍候…' : '输入研究问题，Enter 发送'}
            className="min-h-[40px] flex-1 resize-none rounded-lg border border-slate-700 bg-slate-900 px-2.5 py-2 text-sm text-slate-100 placeholder:text-slate-600 focus:border-sky-500/60 focus:outline-none disabled:cursor-not-allowed disabled:opacity-60"
          />
          <button
            type="button"
            onClick={() => void send()}
            disabled={streaming || !draft.trim()}
            className="inline-flex h-10 shrink-0 items-center gap-1 rounded-lg bg-sky-500 px-3 text-xs font-medium text-white active:bg-sky-400 disabled:cursor-not-allowed disabled:opacity-50 cursor-pointer"
          >
            {streaming ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : null}
            发送
          </button>
        </div>
        <div className="mt-1 flex items-center justify-between gap-3 text-[10px] text-slate-600">
          <span className="truncate">
            {footerTokens != null ? `本轮 tokens: ${footerTokens}` : streaming ? '本轮进行中…' : ''}
          </span>
          <span className="shrink-0">Enter 发送 · Shift+Enter 换行</span>
        </div>
      </div>
    </div>
  )
}
