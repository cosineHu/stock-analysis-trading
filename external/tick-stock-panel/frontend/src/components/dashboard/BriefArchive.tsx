/**
 * 简报存档（M79 桌面适配: 盘前/午盘 widget 共享的保存+历史折叠面）——
 * MARKET_RECAP 档 kind 过滤（与移动端 DailyPage BriefReportHistory 同构镜像）。
 * owner 隔离由后端 M78b 保证（服务端权威注入 owner，列表按读者过滤）。
 */
import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '@/lib/api'
import { toast } from '@/components/Toast'
import { MarkdownRenderer } from '@/components/financials/MarkdownRenderer'

export function BriefArchive({ kind, content, asOf, summary }: {
  kind: 'premarket' | 'midday'
  /** 流式正文完成且无错误时非空（null = 无可存状态，不渲染保存按钮） */
  content: string | null
  asOf: string | null
  summary: string | null
}) {
  const qc = useQueryClient()
  const [busy, setBusy] = useState(false)
  const [open, setOpen] = useState(false)
  const [expanded, setExpanded] = useState<string | null>(null)
  const q = useQuery({
    queryKey: ['market-recap-reports'],
    queryFn: api.marketRecapReportsList,
    staleTime: 60_000,
  })
  const mine = (q.data?.reports ?? []).filter(r => r.kind === kind)

  const save = async () => {
    if (content == null || busy) return
    setBusy(true)
    try {
      await api.marketRecapReportSave({ as_of: asOf ?? undefined, content, kind, summary: summary ?? undefined })
      toast('已存为简报', 'success')
      setOpen(true)
      void qc.invalidateQueries({ queryKey: ['market-recap-reports'] })
    } catch (e) {
      toast(e instanceof Error ? e.message : '保存失败', 'error')
    } finally {
      setBusy(false)
    }
  }

  const remove = async (id: string) => {
    try {
      await api.marketRecapReportDelete(id)
      toast('已删除', 'success')
      if (expanded === id) setExpanded(null)
      void qc.invalidateQueries({ queryKey: ['market-recap-reports'] })
    } catch (e) {
      toast(e instanceof Error ? e.message : '删除失败', 'error')
    }
  }

  const badge = kind === 'premarket' ? '盘前' : '午盘'
  return (
    <div className="mt-1 border-t border-border/60 pt-1">
      {content != null && (
        <button
          onClick={() => void save()}
          disabled={busy}
          className="mb-1 w-full rounded border border-border/60 py-1 text-[10px] text-secondary hover:bg-base/60 disabled:opacity-40"
        >
          {busy ? '保存中…' : '存为简报'}
        </button>
      )}
      <button
        onClick={() => setOpen(v => !v)}
        className="w-full text-center text-[10px] text-muted hover:text-secondary"
      >
        {open ? '收起简报历史' : `简报历史${mine.length > 0 ? `(${mine.length})` : ''}`}
      </button>
      {open && (
        <div className="mt-1 space-y-0.5">
          {mine.length === 0 && (
            <p className="rounded bg-base/40 px-2 py-1 text-[10px] text-muted">
              还没有简报存档——生成后点「存为简报」
            </p>
          )}
          {mine.map(r => (
            <div key={r.id}>
              <button
                onClick={() => setExpanded(expanded === r.id ? null : (r.id ?? null))}
                className="flex w-full items-center gap-1.5 rounded px-1 py-0.5 text-left hover:bg-base/60"
              >
                <span className="shrink-0 rounded bg-accent/15 px-1 text-[9px] text-accent">{badge}</span>
                <span className="min-w-0 flex-1 truncate text-[10px] text-secondary">{r.as_of ?? '—'}</span>
                <span className="shrink-0 text-[9px] text-muted">{r.created_at?.slice(0, 16).replace('T', ' ') ?? ''}</span>
              </button>
              {expanded === r.id && (
                <div className="mt-0.5 rounded bg-base/40 px-1.5 py-1">
                  {r.summary != null && r.summary !== '' && (
                    <p className="mb-0.5 text-[9px] leading-tight text-muted">{r.summary}</p>
                  )}
                  <div className="max-h-40 overflow-y-auto">
                    <MarkdownRenderer content={r.content ?? ''} />
                  </div>
                  <button
                    onClick={() => r.id && void remove(r.id)}
                    className="mt-1 text-[9px] text-bear hover:underline"
                  >
                    删除
                  </button>
                </div>
              )}
            </div>
          ))}
        </div>
      )}
    </div>
  )
}
