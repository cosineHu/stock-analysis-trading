/**
 * 盘前简报 widget（M75 桌面适配: 投资科学盘前日报吸收件）——
 * 隔夜外盘+昨日复盘+今日窗口 → AI 流式简报（/api/market-recap/premarket）。
 * 聚焦输入 + 生成/重新生成 + meta 外盘速览行 + Markdown 流式正文。
 * 错误/未配 AI = 后端 fail-closed 文案原样透出。
 */
import { useState } from 'react'
import { Sparkles } from 'lucide-react'
import { api } from '@/lib/api'
import { MarkdownRenderer } from '@/components/financials/MarkdownRenderer'
import { BriefArchive } from './BriefArchive'

export function PremarketWidget() {
  const [focus, setFocus] = useState('')
  const [content, setContent] = useState('')
  const [summary, setSummary] = useState<string | null>(null)
  const [metaAsOf, setMetaAsOf] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  const run = async () => {
    setBusy(true)
    setContent('')
    setSummary(null)
    setMetaAsOf(null)
    setError('')
    try {
      for await (const ev of api.premarketBriefStream(focus)) {
        if (ev.type === 'meta') {
          setSummary(ev.summary ?? null)
          setMetaAsOf(ev.as_of ?? null)
        }
        else if (ev.type === 'delta') setContent(a => a + (ev.content ?? ''))
        else if (ev.type === 'error') setError(ev.message ?? '生成失败')
        else if (ev.type === 'done') break
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : '生成失败')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="flex h-full flex-col gap-1.5">
      <input
        value={focus}
        onChange={e => setFocus(e.target.value)}
        placeholder="可选：今日关注点（如 隔夜重挫后的情绪传导）"
        disabled={busy}
        className="h-6 rounded bg-base/60 px-1.5 text-[11px] text-foreground outline-none placeholder:text-muted"
      />
      <button
        onClick={() => void run()}
        disabled={busy}
        className="inline-flex h-6 items-center justify-center gap-1 rounded border border-accent/40 bg-accent/10 text-[11px] text-accent hover:bg-accent/20 disabled:opacity-40"
      >
        <Sparkles className="h-3 w-3" />
        {busy ? '生成中…' : content ? '重新生成' : '生成盘前简报'}
      </button>
      {summary != null && summary !== '' && (
        <p className="text-[10px] leading-tight text-muted">外盘速览: {summary}</p>
      )}
      {error !== '' && (
        <p className="rounded border border-bear/30 bg-bear/10 px-1.5 py-1 text-[11px] text-bear">{error}</p>
      )}
      {content !== '' && (
        <div className="min-h-0 flex-1 overflow-y-auto rounded bg-base/40 px-2 py-1.5">
          <MarkdownRenderer content={content} />
        </div>
      )}
      <BriefArchive
        kind="premarket"
        content={busy || error !== '' || content === '' ? null : content}
        asOf={metaAsOf}
        summary={summary}
      />
    </div>
  )
}
