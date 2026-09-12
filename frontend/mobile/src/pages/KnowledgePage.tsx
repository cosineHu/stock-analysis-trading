import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ArrowLeft, BookOpen, RefreshCw, Trophy } from 'lucide-react'
import { SpinLoading } from 'antd-mobile'
import { ApiError } from '../api/client'
import { KNOWLEDGE_PERIOD_LABEL, knowledgeApi, type KnowledgeEntry } from '../api/knowledge'

// 知识库页（§10.9/§10.10 移动化，桌面 custom/knowledge 移动布局 /m/knowledge）：
//   日报条目列表（时段徽标/交易日/标题/结论归档态）→ 点击进详情
//   （日报正文 content_html + 结论卡 win_rate/cumulative_return/benchmark/summary）。
// 结论归档（ADMIN PUT）留在桌面——移动端纯只读。零编造：无结论如实显示「未归档」。

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

function fmtWinRate(v: number | undefined | null): string {
  return v == null ? '—' : `${(v * 100).toFixed(1)}%`
}

function fmtCumReturn(v: number | undefined | null): string {
  if (v == null) return '—'
  return `${v > 0 ? '+' : ''}${(v * 100).toFixed(2)}%`
}

const PERIOD_BADGE: Record<KnowledgeEntry['period'], string> = {
  morning: 'bg-sky-500/15 text-sky-400',
  midday: 'bg-amber-500/15 text-amber-400',
  close: 'bg-violet-500/15 text-violet-400',
}

function EntryRow({ entry, onTap }: { entry: KnowledgeEntry; onTap: () => void }) {
  return (
    <button
      type="button"
      onClick={onTap}
      className="w-full rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-left active:bg-slate-800/60"
    >
      <div className="flex items-center gap-2">
        <span className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${PERIOD_BADGE[entry.period]}`}>
          {KNOWLEDGE_PERIOD_LABEL[entry.period]}
        </span>
        <span className="font-mono text-xs text-slate-400">{entry.trade_date}</span>
        {entry.has_conclusion ? (
          <span className="ml-auto flex items-center gap-1 rounded bg-emerald-500/15 px-1.5 py-0.5 text-[10px] text-emerald-400">
            <Trophy className="h-3 w-3" /> 已归档结论
          </span>
        ) : (
          <span className="ml-auto rounded bg-slate-800 px-1.5 py-0.5 text-[10px] text-slate-500">
            未归档
          </span>
        )}
      </div>
      <p className="mt-1.5 line-clamp-2 text-sm text-slate-200">{entry.title ?? '（无标题）'}</p>
    </button>
  )
}

function ConclusionCard({ entry }: { entry: KnowledgeEntry }) {
  if (!entry.has_conclusion || !entry.conclusion) {
    return (
      <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-xs text-slate-500">
        结论未归档（仅 ADMIN 在桌面端显式归档；零编造）
      </div>
    )
  }
  const c = entry.conclusion
  return (
    <div className="space-y-2 rounded-xl border border-emerald-500/30 bg-emerald-500/5 p-3">
      <p className="flex items-center gap-1.5 text-xs font-semibold text-emerald-400">
        <Trophy className="h-3.5 w-3.5" /> 回测结论
      </p>
      <div className="grid grid-cols-2 gap-2 text-xs">
        <div className="rounded-lg bg-slate-900/60 p-2">
          <p className="text-slate-500">胜率</p>
          <p className="mt-0.5 font-mono text-sm text-slate-100">{fmtWinRate(c.win_rate)}</p>
        </div>
        <div className="rounded-lg bg-slate-900/60 p-2">
          <p className="text-slate-500">累计收益</p>
          <p className={`mt-0.5 font-mono text-sm ${(c.cumulative_return ?? 0) >= 0 ? 'text-red-400' : 'text-emerald-400'}`}>
            {fmtCumReturn(c.cumulative_return)}
          </p>
        </div>
      </div>
      {c.benchmark && (
        <p className="text-xs text-slate-400">
          基准：<span className="text-slate-200">{c.benchmark}</span>
        </p>
      )}
      {c.summary && <p className="text-xs leading-5 text-slate-300">{c.summary}</p>}
      {c.written_at && (
        <p className="text-[10px] text-slate-600">归档于 {String(c.written_at)}</p>
      )}
    </div>
  )
}

function DetailView({ id, onBack }: { id: string; onBack: () => void }) {
  const detailQuery = useQuery({
    queryKey: ['knowledge', 'detail', id],
    queryFn: () => knowledgeApi.detail(id),
  })

  return (
    <div className="space-y-3">
      <button
        type="button"
        onClick={onBack}
        className="flex items-center gap-1 text-sm text-sky-400 active:opacity-70"
      >
        <ArrowLeft className="h-4 w-4" /> 返回列表
      </button>

      {detailQuery.isPending ? (
        <div className="flex items-center gap-2 py-8 text-sm text-slate-400">
          <SpinLoading style={{ '--size': '18px' }} /> 加载中…
        </div>
      ) : detailQuery.isError ? (
        <p className="py-4 text-sm text-red-400">{errText(detailQuery.error)}</p>
      ) : (
        <>
          <ConclusionCard entry={detailQuery.data.entry} />
          <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
            <div
              className="prose prose-invert max-w-none text-sm leading-6 text-slate-300 prose-headings:text-slate-100 prose-a:text-sky-400"
              // 后端由系统日报 markdown 渲染的受信内容（与桌面同源同信任级）
              dangerouslySetInnerHTML={{ __html: detailQuery.data.content_html }}
            />
          </div>
        </>
      )}
    </div>
  )
}

export default function KnowledgePage() {
  const [selectedId, setSelectedId] = useState<string | null>(null)

  const listQuery = useQuery({
    queryKey: ['knowledge', 'list'],
    queryFn: () => knowledgeApi.list(50),
  })

  if (selectedId) {
    return <DetailView id={selectedId} onBack={() => setSelectedId(null)} />
  }

  const entries = listQuery.data?.items ?? []

  return (
    <div className="space-y-3">
      <div className="flex items-center justify-between">
        <p className="flex items-center gap-1.5 text-xs text-slate-500">
          <BookOpen className="h-3.5 w-3.5" />
          系统日报行 · 结论仅 ADMIN 显式归档（零编造）
        </p>
        <button
          type="button"
          onClick={() => void listQuery.refetch()}
          className="text-slate-500 active:opacity-70"
          aria-label="刷新"
        >
          <RefreshCw className="h-4 w-4" />
        </button>
      </div>

      {listQuery.isPending ? (
        <div className="flex items-center gap-2 py-8 text-sm text-slate-400">
          <SpinLoading style={{ '--size': '18px' }} /> 加载中…
        </div>
      ) : listQuery.isError ? (
        <p className="py-4 text-sm text-red-400">{errText(listQuery.error)}</p>
      ) : entries.length === 0 ? (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-6 text-center text-sm text-slate-500">
          暂无日报条目
        </div>
      ) : (
        <div className="space-y-2">
          {entries.map(e => (
            <EntryRow key={e.id} entry={e} onTap={() => setSelectedId(e.id)} />
          ))}
        </div>
      )}
    </div>
  )
}
