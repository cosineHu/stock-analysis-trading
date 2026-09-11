// 知识库页（§10.9 雏形，架构巡检后第一张新特性票）—— extensions 插槽页：
//   列表态（period 徽标 / trade_date / title / 结论归档徽标）+ 详情态
//   （结构化结论卡片：胜率 / 累乘收益 / 对照基准 + summary + 正文 iframe sandbox
//   受控渲染〔ai-daily 同款〕）+ ADMIN 归档结论表单（零编造：conclusion 仅显式
//   写入，未归档条目如实标「未归档」）。
// 数据走本仓 /api/knowledge/*（裸投影，ADR-0009 workbench 查询面）；非 ADMIN 写
// 入 403 KNOW-403 原样展示。
import { useMemo, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { BookOpen, Loader2, ShieldCheck } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { cn } from '@/lib/cn'
import { knowledgeApi, knowledgeQK, type KnowledgeEntry } from './api'

const PERIOD_LABEL: Record<string, string> = {
  morning: '晨报',
  midday: '午报',
  close: '收盘',
}

function fmtPct(v: number | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${(v * 100).toFixed(1)}%`
}

function errText(err: unknown): string {
  if (err instanceof Error) {
    const e = err as Error & { code?: string }
    return e.code ? `${e.message}（${e.code}）` : e.message
  }
  return String(err)
}

function ConclusionCard({ entry }: { entry: KnowledgeEntry }) {
  if (!entry.has_conclusion || !entry.conclusion) {
    return (
      <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-3 text-xs text-slate-400">
        结论未归档——由 ADMIN 通过结论归档接口写入（零编造：无自动预填）。
      </div>
    )
  }
  const c = entry.conclusion
  return (
    <div className="grid grid-cols-3 gap-2">
      <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-3">
        <p className="text-xs text-slate-500">胜率</p>
        <p className="mt-1 text-lg font-semibold text-emerald-300">{fmtPct(c.win_rate)}</p>
      </div>
      <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-3">
        <p className="text-xs text-slate-500">累乘收益</p>
        <p className={cn('mt-1 text-lg font-semibold', (c.cumulative_return ?? 0) >= 0 ? 'text-emerald-300' : 'text-red-300')}>
          {fmtPct(c.cumulative_return)}
        </p>
      </div>
      <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-3">
        <p className="text-xs text-slate-500">对照基准</p>
        <p className="mt-1 text-sm font-medium text-slate-200">{c.benchmark ?? '—'}</p>
      </div>
      {c.summary ? (
        <p className="col-span-3 rounded-lg border border-slate-800 bg-slate-900/40 p-3 text-xs leading-5 text-slate-300">
          {c.summary}
        </p>
      ) : null}
    </div>
  )
}

function ArchiveForm({ id }: { id: string }) {
  const queryClient = useQueryClient()
  const [open, setOpen] = useState(false)
  const [winRate, setWinRate] = useState('')
  const [cumReturn, setCumReturn] = useState('')
  const [benchmark, setBenchmark] = useState('')
  const [summary, setSummary] = useState('')
  const mutation = useMutation({
    mutationFn: () =>
      knowledgeApi.putConclusion(id, {
        win_rate: Number(winRate),
        cumulative_return: Number(cumReturn),
        benchmark,
        summary: summary || undefined,
      }),
    onSuccess: () => {
      setOpen(false)
      void queryClient.invalidateQueries({ queryKey: knowledgeQK.detail(id) })
      void queryClient.invalidateQueries({ queryKey: knowledgeQK.list(100) })
    },
  })

  if (!open) {
    return (
      <button
        className="inline-flex items-center gap-1.5 rounded-md border border-slate-700 px-3 py-1.5 text-xs text-slate-300 hover:border-slate-500"
        onClick={() => setOpen(true)}
      >
        <ShieldCheck size={14} /> 归档结论（ADMIN）
      </button>
    )
  }
  return (
    <div className="space-y-2 rounded-lg border border-slate-800 bg-slate-900/60 p-3">
      <div className="grid grid-cols-3 gap-2">
        <input className="rounded border border-slate-700 bg-slate-950 px-2 py-1.5 text-xs" placeholder="胜率 0-1" value={winRate} onChange={e => setWinRate(e.target.value)} />
        <input className="rounded border border-slate-700 bg-slate-950 px-2 py-1.5 text-xs" placeholder="累乘收益（小数）" value={cumReturn} onChange={e => setCumReturn(e.target.value)} />
        <input className="rounded border border-slate-700 bg-slate-950 px-2 py-1.5 text-xs" placeholder="对照基准" value={benchmark} onChange={e => setBenchmark(e.target.value)} />
      </div>
      <input className="w-full rounded border border-slate-700 bg-slate-950 px-2 py-1.5 text-xs" placeholder="结论摘要（可选）" value={summary} onChange={e => setSummary(e.target.value)} />
      {mutation.isError ? (
        <p className="text-xs text-red-400">{errText(mutation.error)}</p>
      ) : null}
      <div className="flex gap-2">
        <button
          className="rounded-md bg-emerald-700 px-3 py-1.5 text-xs text-white hover:bg-emerald-600 disabled:opacity-50"
          disabled={mutation.isPending}
          onClick={() => mutation.mutate()}
        >
          提交归档
        </button>
        <button className="rounded-md border border-slate-700 px-3 py-1.5 text-xs text-slate-400" onClick={() => setOpen(false)}>
          取消
        </button>
      </div>
    </div>
  )
}

export function KnowledgePage() {
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const listQ = useQuery({ queryKey: knowledgeQK.list(100), queryFn: () => knowledgeApi.list(100) })
  const detailQ = useQuery({
    queryKey: knowledgeQK.detail(selectedId ?? ''),
    queryFn: () => knowledgeApi.detail(selectedId!),
    enabled: selectedId != null,
  })

  const entries = useMemo(() => listQ.data?.items ?? [], [listQ.data])

  return (
    <div className="min-h-screen bg-[#0d1117]">
      <div className="mx-auto max-w-6xl px-4 py-6">
        <PageHeader
          title="研究知识库"
          subtitle="回测结论 / 策略研究文章化（§10.9 雏形）——结论结构化归档，正文随日报全文"
        />
        {selectedId == null ? (
          listQ.isPending ? (
            <div className="flex items-center gap-2 py-10 text-sm text-slate-400">
              <Loader2 className="animate-spin" size={16} /> 加载中…
            </div>
          ) : listQ.isError ? (
            <p className="py-6 text-sm text-red-400">{errText(listQ.error)}</p>
          ) : entries.length === 0 ? (
            <EmptyState title="暂无知识库条目" />
          ) : (
            <div className="overflow-hidden rounded-xl border border-slate-800">
              <table className="w-full text-left text-sm">
                <thead className="bg-slate-900/80 text-xs uppercase tracking-wider text-slate-500">
                  <tr>
                    <th className="px-4 py-2.5">时段</th>
                    <th className="px-4 py-2.5">交易日</th>
                    <th className="px-4 py-2.5">标题</th>
                    <th className="px-4 py-2.5">结论</th>
                  </tr>
                </thead>
                <tbody>
                  {entries.map(e => (
                    <tr
                      key={e.id}
                      className="cursor-pointer border-t border-slate-800 hover:bg-slate-900/60"
                      onClick={() => setSelectedId(e.id)}
                    >
                      <td className="px-4 py-2.5">
                        <span className="rounded bg-slate-800 px-2 py-0.5 text-xs text-slate-300">
                          {PERIOD_LABEL[e.period] ?? e.period}
                        </span>
                      </td>
                      <td className="px-4 py-2.5 text-slate-400">{e.trade_date}</td>
                      <td className="px-4 py-2.5 text-slate-200">{e.title ?? '（无标题）'}</td>
                      <td className="px-4 py-2.5">
                        {e.has_conclusion ? (
                          <span className="rounded bg-emerald-900/50 px-2 py-0.5 text-xs text-emerald-300">已归档</span>
                        ) : (
                          <span className="rounded bg-slate-800 px-2 py-0.5 text-xs text-slate-500">未归档</span>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )
        ) : detailQ.isPending || detailQ.isError ? (
          <div className="py-10 text-sm text-slate-400">
            {detailQ.isError ? errText(detailQ.error) : (
              <span className="inline-flex items-center gap-2">
                <Loader2 className="animate-spin" size={16} /> 加载中…
              </span>
            )}
          </div>
        ) : (
          <div className="space-y-4">
            <button className="text-xs text-slate-400 hover:text-slate-200" onClick={() => setSelectedId(null)}>
              ← 返回列表
            </button>
            <div className="flex items-start justify-between gap-4">
              <div>
                <h2 className="text-lg font-semibold text-slate-100">
                  {detailQ.data.entry.title ?? '（无标题）'}
                </h2>
                <p className="mt-1 text-xs text-slate-500">
                  {PERIOD_LABEL[detailQ.data.entry.period] ?? detailQ.data.entry.period} ·{' '}
                  {detailQ.data.entry.trade_date}
                </p>
              </div>
              <ArchiveForm id={detailQ.data.entry.id} />
            </div>
            <ConclusionCard entry={detailQ.data.entry} />
            <div className="overflow-hidden rounded-xl border border-slate-800">
              {/* 正文：后端模板渲染结果，iframe sandbox 受控渲染（ai-daily 同款） */}
              <iframe
                title="知识库正文（sandbox 受控渲染）"
                sandbox=""
                srcDoc={detailQ.data.content_html}
                className="h-[70vh] w-full border-0 bg-[#12151c]"
              />
            </div>
          </div>
        )}
        {selectedId == null ? (
          <p className="mt-6 inline-flex items-center gap-1.5 text-xs text-slate-600">
            <BookOpen size={12} /> 条目 = 系统日报行；结论仅 ADMIN 显式归档（零编造）
          </p>
        ) : null}
      </div>
    </div>
  )
}
