import { useCallback, useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { Button, TextArea } from 'antd-mobile'
import {
  assistantChatStream,
  assistantSessions,
  assistantStatus,
  assistantSuggests,
  decideAssistantAction,
  syncAssistantSessions,
} from '../api/assistant'
import type { QuickSuggest } from '../api/assistant'
import Markdown from '../components/Markdown'
import SaveSnapshotDialog from '../components/SaveSnapshotDialog'
import type { SnapshotPrefill } from '../components/SaveSnapshotDialog'
import { Archive } from 'lucide-react'
import { confirmButtons, confirmCardOf, confirmToast } from '../lib/assistantConfirm'
import type { ConfirmCard } from '../lib/assistantConfirm'
import { authApi } from '../api/auth'
import type { AssistantChartPayload } from '../api/assistant'
import { AssistantChartCard } from '../components/AssistantChartCard'
import { findActiveSession } from '../lib/assistantSessions'

// AI 助手移动面（mobile-assistant 票）：桌面悬浮球抽屉的移动对话形态。
// 协议全复用（NDJSON 事件流 + 确认闸门三态 + 会话服务端同步），UI 按
// 移动惯例重排（全屏气泡流 + 底部输入条）。本地会话 localStorage 持久
// （秒开）+ 服务端 PUT 同步（换设备可见；GET 合并在页载入时静默执行）。

const MAX_INPUT_CHARS = 2000
const HISTORY_TAIL = 16 // 发送历史截尾（桌面同口径）
const SESSIONS_KEY = 'assistant.mobile.sessions.v1'

interface UiMessage {
  id: string
  role: 'user' | 'assistant'
  content: string
  streaming?: boolean
}

interface Footprint {
  id: string
  name: string
  ok?: boolean
  summary: string
  /** 工具执行耗时（后端 tool_result.elapsed_ms）。桌面端展示，移动端此前丢弃。 */
  elapsedMs?: number
  /** M57：附图随足迹持久（localStorage 同路径，图表点数封顶由后端保证）。 */
  charts?: AssistantChartPayload[]
}

interface UiSession {
  id: string
  title: string
  createdAt: number
  messages: UiMessage[]
  footprints: Footprint[]
}

function newSession(): UiSession {
  return { id: `s-${Date.now()}`, title: '新会话', createdAt: Date.now(), messages: [], footprints: [] }
}

function loadLocal(username: string): UiSession {
  try {
    const raw = localStorage.getItem(`${SESSIONS_KEY}.${username}`)
    if (raw) {
      const parsed = JSON.parse(raw) as UiSession
      if (parsed && Array.isArray(parsed.messages)) return parsed
    }
  } catch { /* 损坏降级新会话 */ }
  return newSession()
}

function uid(): string {
  return `m-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`
}

function Bubble({ children, own }: { children: ReactNode; own: boolean }) {
  return (
    <div className={`flex ${own ? 'justify-end' : 'justify-start'}`}>
      <div
        className={`max-w-[85%] rounded-2xl px-3 py-2 text-[13px] leading-relaxed whitespace-pre-wrap break-words ${
          own ? 'bg-sky-600/80 text-slate-50' : 'border border-slate-800 bg-slate-900/80 text-slate-200'
        }`}
      >
        {children}
      </div>
    </div>
  )
}

export default function AssistantPage() {
  const [status, setStatus] = useState<{ configured: boolean; model: string } | null>(null)
  const [suggests, setSuggests] = useState<QuickSuggest[]>([])
  // 本地会话按登录用户隔离（缺陷修复：原 key 不带 userId，同浏览器多账号
  // 会读到上一账号的会话）。owner 未就绪前 session 保持空，恢复在其后进行。
  const [owner, setOwner] = useState<string | null>(null)
  const [session, setSession] = useState<UiSession>(() => newSession())
  const [input, setInput] = useState('')
  const [sending, setSending] = useState(false)
  const [confirms, setConfirms] = useState<ConfirmCard[]>([])
  const [sendErr, setSendErr] = useState<string | null>(null)
  const [snapshot, setSnapshot] = useState<SnapshotPrefill | null>(null)
  const streamAbort = useRef<AbortController | null>(null)
  const streamGeneration = useRef(0)
  const mountedRef = useRef(false)
  const bottomRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      streamGeneration.current++
      streamAbort.current?.abort()
      streamAbort.current = null
    }
  }, [])

  useEffect(() => {
    void authApi.me().then(me => setOwner(me.username)).catch(() => setOwner(null))
    void assistantStatus().then(s => setStatus({ configured: s.configured, model: s.model })).catch(() => setStatus({ configured: false, model: '' }))
    void assistantSuggests().then(setSuggests).catch(() => setSuggests([]))
  }, [])

  // owner 就绪后从该用户的本地会话恢复；本地为空且服务端有 → 采用服务端活跃会话
  useEffect(() => {
    if (owner == null) return
    const local = loadLocal(owner)
    setSession(local)
    void assistantSessions()
      .then(resp => {
        if (local.messages.length === 0 && resp.sessions.length > 0) {
          // 请求期间若用户已开始新会话，不让迟到的远端恢复覆盖本地输入。
          if (loadLocal(owner).messages.length > 0) return
          const remote = findActiveSession(resp.sessions, resp.activeId)!
          const restored: UiSession = {
            id: remote.id, title: remote.title, createdAt: remote.createdAt,
            messages: remote.messages.map(m => ({ id: uid(), role: m.role, content: m.content })),
            footprints: [],
          }
          setSession(restored)
        }
      })
      .catch(() => { /* 同步面不可用静默 */ })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [owner])

  // 会话变更：本地持久 + 服务端同步（fire-and-forget）
  useEffect(() => {
    try {
      // owner 未就绪（或未登录）不落盘——避免写进错误的用户分区
      if (owner != null) {
        localStorage.setItem(`${SESSIONS_KEY}.${owner}`, JSON.stringify(session))
      }
    } catch { /* 配额满静默 */ }
    if (owner != null && session.messages.length > 0) {
      // 先读远端合并再写（后端 save 是整体覆盖，直接 PUT 会删掉别的设备的会话）
      void syncAssistantSessions(
        [{ id: session.id, title: session.title, createdAt: session.createdAt,
           messages: session.messages.filter(m => m.content).map(m => ({ role: m.role, content: m.content })) }],
        session.id,
      )
    }
  }, [session, owner])

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth' })
  }, [session.messages.length, session.messages[session.messages.length - 1]?.content])

  const send = useCallback(async (text: string) => {
    const trimmed = text.trim()
    if (!trimmed || sending || !status?.configured) return
    setSendErr(null)
    const userMsg: UiMessage = { id: uid(), role: 'user', content: trimmed }
    const asstId = uid()
    setSession(prev => ({
      ...prev,
      title: prev.messages.length === 0 ? trimmed.slice(0, 16) : prev.title,
      messages: [...prev.messages, userMsg, { id: asstId, role: 'assistant', content: '', streaming: true }],
    }))
    setInput('')
    setSending(true)
    const history = [...session.messages, userMsg]
      .filter(m => m.content)
      .slice(-HISTORY_TAIL)
      .map(m => ({ role: m.role, content: m.content }))
    const ctrl = new AbortController()
    const generation = ++streamGeneration.current
    streamAbort.current = ctrl
    try {
      for await (const ev of assistantChatStream({ messages: history }, ctrl.signal)) {
        if (!mountedRef.current || generation !== streamGeneration.current) break
        if (ev.type === 'delta' && ev.content) {
          setSession(prev => ({
            ...prev,
            messages: prev.messages.map(m => (m.id === asstId ? { ...m, content: m.content + ev.content } : m)),
          }))
        } else if (ev.type === 'tool_result') {
          setSession(prev => ({
            ...prev,
            footprints: [...prev.footprints, {
              id: ev.call_id ?? uid(),
              name: ev.name ?? '',
              ok: ev.ok,
              summary: ev.summary ?? '',
              elapsedMs: ev.elapsed_ms,
              charts: ev.charts,
            }],
          }))
        } else if (ev.type === 'action_confirm' || ev.type === 'rounds_confirm') {
          // 两类确认（写操作 / 轮次检查点）共用一张卡，映射见 lib/assistantConfirm。
          // rounds_confirm 这一支曾经缺失——后端发检查点后阻塞等决策，移动端
          // 不认事件就看不到卡，只能干等 120s 超时。
          const card = confirmCardOf(ev)
          if (card) setConfirms(prev => [...prev, card])
        } else if (ev.type === 'notice' && ev.message) {
          setSession(prev => ({ ...prev, footprints: [...prev.footprints, { id: uid(), name: 'notice', summary: ev.message! }] }))
        } else if (ev.type === 'error') {
          setSendErr(`${ev.message ?? '生成失败'}${ev.hint ? `（${ev.hint}）` : ''}`)
        } else if (ev.type === 'done') {
          break
        }
      }
    } catch (e) {
      if (mountedRef.current && generation === streamGeneration.current) {
        setSendErr(e instanceof Error ? e.message : '对话失败')
      }
    } finally {
      if (streamAbort.current === ctrl) streamAbort.current = null
      if (mountedRef.current && generation === streamGeneration.current) {
        setSession(prev => ({ ...prev, messages: prev.messages.map(m => (m.id === asstId ? { ...m, streaming: false } : m)) }))
        setSending(false)
      }
    }
  }, [sending, status, session.messages])

  const decide = async (card: ConfirmCard, approve: boolean) => {
    try {
      await decideAssistantAction(card.callId, approve)
      setConfirms(prev => prev.filter(c => c.callId !== card.callId))
      ToastShow(confirmToast(card, approve))
    } catch (e) {
      ToastShow(`确认失败：${e instanceof Error ? e.message : '未知'}`)
    }
  }

  const resetSession = () => {
    streamGeneration.current++
    streamAbort.current?.abort()
    setSending(false)
    setConfirms([])
    setSendErr(null)
    setSession(newSession())
  }

  return (
    <div className="flex min-h-[70vh] flex-col">
      {/* 状态条 */}
      {status && (
        <p className="mb-2 px-1 text-[11px] text-slate-500">
          {status.configured ? `AI 助手 · ${status.model}` : 'AI 助手未配置（需 AI_* 环境变量，见部署文档）'}
        </p>
      )}

      {/* 消息流 */}
      <div className="flex-1 space-y-2.5">
        {session.messages.length === 0 && (
          <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
            {status?.configured
              ? '基于本地真实数据回答 · 每次取数都可展开核对'
              : '配置 AI 后即可在此对话（行情/自选/策略/数据面查询）'}
          </div>
        )}
        {session.messages.map(m => (
          <div key={m.id}>
            <Bubble own={m.role === 'user'}>
              {m.role === 'assistant' && m.content ? (
                // AI 产出为 markdown（**粗体**/表格/列表）——结构化渲染；流式增量未闭合标记保形降级
                <Markdown>{m.content}</Markdown>
              ) : (
                m.content || (m.streaming ? '…' : '')
              )}
            </Bubble>
            {m.role === 'assistant' && !m.streaming && m.content && (
              <button
                type="button"
                onClick={() => setSnapshot({
                  source: 'assistant',
                  subject: '',
                  title: session.title || '',
                  conclusion: m.content,
                  // 证据自动采集：本轮工具足迹（成功调用）→ 证据条，cap 8（VT 依据可回溯）
                  evidence: session.footprints
                    .filter(f => f.ok !== false && f.name !== 'notice' && f.name)
                    .slice(-8)
                    .map(f => ({ kind: 'tool', ref: `${f.name} ${f.summary}`.slice(0, 80) })),
                })}
                className="mt-0.5 flex items-center gap-1 text-[10px] text-slate-600 active:text-slate-400"
              >
                <Archive className="h-3 w-3" /> 存为研究快照
              </button>
            )}
          </div>
        ))}
        {session.footprints.length > 0 && (
          <div className="rounded-xl border border-slate-800 bg-slate-900/40 px-3 py-2">
            {session.footprints.slice(-6).map(f => (
              <p key={f.id} className="truncate text-[11px] text-slate-500">
                <span className={f.ok === false ? 'text-amber-400' : 'text-emerald-400'}>▣</span>{' '}
                {f.name === 'notice' ? '' : `${f.name} · `}{f.summary}
                {typeof f.elapsedMs === 'number' && f.elapsedMs > 0 && (
                  <span className="ml-1 text-slate-600">{f.elapsedMs}ms</span>
                )}
              </p>
            ))}
            {/* M57：附图卡（有图的足迹渲染在其 summary 行之下，最近 3 张防淹没） */}
            {session.footprints.slice(-6).flatMap(f => f.charts ?? []).slice(-3).map((c, i) => (
              <div key={`chart-${i}`} className="mt-2 first:mt-0">
                <AssistantChartCard chart={c} />
              </div>
            ))}
          </div>
        )}
        {confirms.map(c => (
          <div
            key={c.callId}
            className={`rounded-xl border p-3 ${
              c.kind === 'rounds'
                ? 'border-sky-500/40 bg-sky-500/10'
                : 'border-amber-500/40 bg-amber-500/10'
            }`}
          >
            <p className={`text-xs font-medium ${c.kind === 'rounds' ? 'text-sky-300' : 'text-amber-300'}`}>
              {c.kind === 'rounds' ? `轮次检查点 · ${c.label}` : (c.label || c.name)}
            </p>
            <p className="mt-1 text-[11px] text-slate-400">{c.risk}</p>
            <div className="mt-2 flex gap-2">
              <Button size="mini" color="primary" onClick={() => void decide(c, true)}>
                {confirmButtons(c).approve}
              </Button>
              <Button size="mini" fill="outline" onClick={() => void decide(c, false)}>
                {confirmButtons(c).deny}
              </Button>
            </div>
          </div>
        ))}
        {sendErr && (
          <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-[11px] text-rose-400">{sendErr}</p>
        )}
        <div ref={bottomRef} />
      </div>

      <SaveSnapshotDialog prefill={snapshot} onClose={() => setSnapshot(null)} />

      {/* 快捷指令（空会话） */}
      {session.messages.length === 0 && suggests.length > 0 && status?.configured && (
        <div className="mt-3 flex flex-wrap gap-1.5">
          {suggests.slice(0, 11).map(s => (
            <button
              key={s.id}
              onClick={() => void send(s.prompt)}
              className="rounded-full border border-slate-700 bg-slate-900/70 px-2.5 py-1 text-[11px] text-slate-300 active:bg-slate-800"
            >
              {s.label}
            </button>
          ))}
        </div>
      )}

      {/* 底部输入条 */}
      <div className="sticky bottom-14 mt-3 flex items-end gap-2 border-t border-slate-800 pt-2">
        <TextArea
          placeholder={status?.configured ? '问点什么…' : 'AI 未配置'}
          value={input}
          onChange={setInput}
          maxLength={MAX_INPUT_CHARS}
          rows={1}
          autoSize={{ minRows: 1, maxRows: 4 }}
          className="flex-1 rounded-lg border border-slate-800 bg-slate-900/70 text-[13px]"
          disabled={!status?.configured}
        />
        {sending ? (
          <Button size="small" color="warning" onClick={() => streamAbort.current?.abort()}>停止</Button>
        ) : (
          <Button
            size="small"
            color="primary"
            disabled={!input.trim() || !status?.configured}
            onClick={() => void send(input)}
          >
            发送
          </Button>
        )}
        <Button size="mini" fill="none" onClick={resetSession} className="shrink-0 text-slate-500">新</Button>
      </div>
    </div>
  )
}

// antd-mobile Toast 是命令式导入——延迟引用避免顶层副作用
function ToastShow(content: string) {
  void import('antd-mobile').then(({ Toast }) => Toast.show({ content, duration: 1500 }))
}
