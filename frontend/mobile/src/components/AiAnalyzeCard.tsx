import { useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { SpinLoading, TextArea } from 'antd-mobile'
import Markdown from '../components/Markdown'
import { aiAnalyzeStream } from '../api/analyze'
import type { AiAnalyzeEvent, AiAnalyzeMeta } from '../lib/analyzeStream'

// AI 分析流式卡（M62 共享组件）——四条 analyze 流（market-recap / stock-analysis /
// financials / rps rotation-analyze）的统一移动消费面：focus 可选输入 + 生成/停止 +
// meta 信息行（有啥显示啥，键缺省不造）+ Markdown 流式渲染 + error 红字如实
// （未配 AI / 无数据 = 后端 fail-closed 文案原样透出）。
// 事件族解析在 lib/analyzeStream.ts（纯函数，node:test 锁）。

function metaLine(m: AiAnalyzeMeta): string {
  const parts: string[] = []
  if (m.as_of != null) parts.push(`数据日 ${m.as_of}`)
  if (m.symbol != null) parts.push(`标的 ${m.symbol}`)
  if (m.days != null) parts.push(`回看 ${m.days} 日`)
  if (m.emotion_label != null) parts.push(`情绪 ${m.emotion_label}`)
  if (m.emotion_score != null) parts.push(`(${m.emotion_score.toFixed(0)}分)`)
  if (m.close != null) parts.push(`收盘 ${m.close.toFixed(2)}`)
  return parts.join(' · ')
}

export function AiAnalyzeCard({
  path,
  body,
  focusPlaceholder,
  footer,
}: {
  path: string
  /** 除 focus 外的请求体（focus 由本组件输入框提供，空白剔除）。 */
  body: Record<string, unknown>
  focusPlaceholder: string
  /** M64：卡内流状态透出（生成完/出错/中断均触发重渲）——调用方挂「存为报告」等动作。 */
  footer?: (state: { content: string; err: string | null; streaming: boolean; meta: AiAnalyzeMeta | null }) => ReactNode
}) {
  const [focus, setFocus] = useState('')
  const [streaming, setStreaming] = useState(false)
  const [meta, setMeta] = useState<AiAnalyzeMeta | null>(null)
  const [content, setContent] = useState('')
  const [err, setErr] = useState<string | null>(null)
  const abortRef = useRef<AbortController | null>(null)
  const mountedRef = useRef(true)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
    }
  }, [])

  const run = async () => {
    const ctrl = new AbortController()
    abortRef.current = ctrl
    setStreaming(true)
    setErr(null)
    setMeta(null)
    setContent('')
    try {
      for await (const ev of aiAnalyzeStream(
        path,
        { ...body, focus: focus.trim() || undefined },
        ctrl.signal,
      )) {
        if (!mountedRef.current) break
        const e: AiAnalyzeEvent = ev
        if (e.type === 'meta') {
          setMeta(e)
        } else if (e.type === 'delta') {
          setContent(prev => prev + e.content)
        } else if (e.type === 'error') {
          setErr(e.message)
          break
        } else if (e.type === 'done') {
          break
        }
      }
    } catch (e2) {
      // 中断 = 用户主动停止，非错误
      if (mountedRef.current && !(e2 instanceof DOMException && e2.name === 'AbortError')) {
        setErr(e2 instanceof Error ? e2.message : '生成失败')
      }
    } finally {
      if (abortRef.current === ctrl) abortRef.current = null
      if (mountedRef.current) setStreaming(false)
    }
  }

  return (
    <div className="space-y-2">
      <TextArea
        placeholder={focusPlaceholder}
        value={focus}
        onChange={setFocus}
        maxLength={200}
        rows={1}
        autoSize={{ minRows: 1, maxRows: 3 }}
        disabled={streaming}
        className="rounded-xl border border-slate-800 bg-slate-900/60 text-xs"
      />
      <button
        type="button"
        onClick={() => (streaming ? abortRef.current?.abort() : void run())}
        className={`w-full rounded-xl border py-2 text-xs transition-colors ${
          streaming
            ? 'border-slate-700 text-slate-400 active:bg-slate-800'
            : 'border-sky-500/40 bg-sky-500/10 text-sky-300 active:bg-sky-500/20'
        }`}
      >
        {streaming ? '停止生成' : content ? '重新生成' : '生成 AI 分析'}
      </button>
      {meta && (metaLine(meta) || meta.summary) && (
        <p className="px-1 text-[10px] text-slate-500">
          {metaLine(meta)}
          {metaLine(meta) && meta.summary ? ' — ' : ''}
          {meta.summary}
        </p>
      )}
      {err && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {err}
        </p>
      )}
      {content && (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2">
          <Markdown>{content}</Markdown>
        </div>
      )}
      {streaming && !content && (
        <div className="grid place-items-center py-10"><SpinLoading color="primary" /></div>
      )}
      {footer?.({ content, err, streaming, meta })}
    </div>
  )
}
