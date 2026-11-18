import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { SpinLoading, TextArea } from 'antd-mobile'
import { ArrowLeft, Download, FileArchive, Plus } from 'lucide-react'
import { artifactApi } from '../api/artifacts'
import type { ArtifactDraft, ArtifactSubjectRow, ResearchArtifact } from '../api/artifacts'
import { ApiError } from '../api/client'

// 研究档案页（M12-P2 票）：VT "research that outlives the chat" 的移动形态。
// 三层：subject 列表 → 某 subject 版本时间线（最新在前）→ 快照卡（结论 +
// 证据徽章 + 环境快照 + missing 如实）。新建快照表单：来源四值（research/
// assistant/daily/manual）+ subject + 结论——context 由服务端取当下真实值
// 填充（页面不采集环境，防伪造快照时刻）。红线：只记录已发生的判断，不
// 生成建议；三源页面一键预填留后续票（MVP 表单固化，偏差入册设计稿§P2）。

const SOURCE_META: Record<ResearchArtifact['source'], { label: string; cls: string }> = {
  research: { label: '研究', cls: 'bg-sky-500/15 text-sky-400' },
  assistant: { label: '助手', cls: 'bg-emerald-500/15 text-emerald-400' },
  daily: { label: '日报', cls: 'bg-violet-500/15 text-violet-400' },
  manual: { label: '手动', cls: 'bg-slate-500/15 text-slate-400' },
}

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

function fmtTime(ms: number): string {
  const d = new Date(ms)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

/** 快照卡：vN 徽章 + 来源 + 结论全文 + 证据徽章行 + 环境快照 chips + missing */
function VersionCard({ a }: { a: ResearchArtifact }) {
  const src = SOURCE_META[a.source] ?? SOURCE_META.manual
  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="mb-1.5 flex items-center gap-1.5">
        <span className="rounded bg-slate-800 px-1.5 py-0.5 font-mono text-[10px] text-slate-300">
          v{a.version}
        </span>
        <span className={`rounded px-1.5 py-0.5 text-[9px] ${src.cls}`}>{src.label}</span>
        {a.title && <span className="truncate text-[11px] text-slate-400">{a.title}</span>}
        <span className="ml-auto shrink-0 text-[9px] text-slate-600">{fmtTime(a.created_at)}</span>
      </div>
      <p className="whitespace-pre-wrap text-[12px] leading-relaxed text-slate-200">
        {a.conclusion}
      </p>
      {a.evidence.length > 0 && (
        <div className="mt-1.5 flex flex-wrap gap-1">
          {a.evidence.map((ev, i) => (
            <span key={i} className="rounded bg-sky-500/10 px-1.5 py-0.5 text-[9px] text-sky-400">
              {ev.kind} · {ev.ref}
            </span>
          ))}
        </div>
      )}
      <div className="mt-1.5 flex flex-wrap gap-x-2 text-[9px] text-slate-600">
        <span>环境 {a.context.phase ?? '—'} / {a.context.state ?? '—'}</span>
        <span>自选 {a.context.watch_count ?? '—'} 只</span>
        <span>数据日 {a.context.as_of_date ?? '—'}</span>
      </div>
      {a.missing.length > 0 && (
        <p className="mt-1 text-[9px] leading-relaxed text-amber-400/70">
          缺失证据：{a.missing.join('；')}
        </p>
      )}
    </div>
  )
}

/** 新建快照表单（native form——antd-mobile Input 组件自动化兼容性已踩坑，TextArea 可用） */
function CreateForm({ onDone }: { onDone: () => void }) {
  const qc = useQueryClient()
  const [subject, setSubject] = useState('')
  const [title, setTitle] = useState('')
  const [source, setSource] = useState<ResearchArtifact['source']>('manual')
  const [conclusion, setConclusion] = useState('')
  const [missing, setMissing] = useState('')
  const [error, setError] = useState('')
  const [submitting, setSubmitting] = useState(false)

  const submit = async () => {
    setError('')
    if (!subject.trim() || !conclusion.trim()) {
      setError('subject 与结论必填')
      return
    }
    setSubmitting(true)
    try {
      const draft: ArtifactDraft = {
        subject: subject.trim(),
        title: title.trim(),
        source,
        conclusion: conclusion.trim(),
        evidence: [],
        missing: missing.split(/[；;\n]/).map(s => s.trim()).filter(Boolean),
      }
      await artifactApi.create(draft)
      await qc.invalidateQueries({ queryKey: ['artifact-subjects'] })
      onDone()
    } catch (e) {
      setError(errText(e))
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <div className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <h2 className="mb-2 text-[13px] font-medium text-slate-300">新建研究快照</h2>
      <input
        value={subject}
        onChange={e => setSubject(e.target.value)}
        placeholder="主题（如 600519.SH 或「2026-11 修复期判断」）"
        className="mb-2 w-full rounded-lg border border-slate-800 bg-slate-800/40 px-2.5 py-1.5 text-[12px] text-slate-200 placeholder:text-slate-600"
      />
      <input
        value={title}
        onChange={e => setTitle(e.target.value)}
        placeholder="标题（可选，≤80 字符）"
        className="mb-2 w-full rounded-lg border border-slate-800 bg-slate-800/40 px-2.5 py-1.5 text-[12px] text-slate-200 placeholder:text-slate-600"
      />
      <div className="mb-2 flex gap-1.5">
        {(Object.keys(SOURCE_META) as ResearchArtifact['source'][]).map(k => (
          <button
            key={k}
            type="button"
            onClick={() => setSource(k)}
            className={`rounded px-2 py-1 text-[10px] ${source === k ? SOURCE_META[k].cls : 'bg-slate-800 text-slate-500'}`}
          >
            {SOURCE_META[k].label}
          </button>
        ))}
      </div>
      <TextArea
        value={conclusion}
        onChange={v => setConclusion(v)}
        placeholder="当时的判断结论（粘贴或撰写；≤4000 字符）"
        rows={4}
        className="mb-2 rounded-lg border border-slate-800 bg-slate-800/40 px-2 py-1.5 text-[12px] text-slate-200"
      />
      <TextArea
        value={missing}
        onChange={v => setMissing(v)}
        placeholder="缺失证据（可选，分号分隔——如实记录，保持可见）"
        rows={1}
        className="mb-2 rounded-lg border border-slate-800 bg-slate-800/40 px-2 py-1.5 text-[12px] text-slate-200"
      />
      {error && <p className="mb-2 text-[11px] text-rose-400">{error}</p>}
      <div className="flex gap-2">
        <button
          type="button"
          disabled={submitting}
          onClick={submit}
          className="flex-1 rounded-lg bg-sky-500/20 py-2 text-[12px] text-sky-300 active:bg-sky-500/30 disabled:opacity-50"
        >
          {submitting ? '固化中…' : '固化快照'}
        </button>
        <button
          type="button"
          onClick={onDone}
          className="rounded-lg bg-slate-800 px-4 py-2 text-[12px] text-slate-400"
        >
          取消
        </button>
      </div>
      <p className="mt-1.5 text-[9px] leading-relaxed text-slate-600">
        环境快照（阶段/自选数/数据日）由服务端在固化时刻自动采集；快照不可删改。
      </p>
    </div>
  )
}

export default function ArtifactsPage() {
  const [openSubject, setOpenSubject] = useState<string | null>(null)
  const [creating, setCreating] = useState(false)

  const subjectsQ = useQuery({
    queryKey: ['artifact-subjects'],
    queryFn: artifactApi.list,
    staleTime: 60_000,
  })
  const versionsQ = useQuery({
    queryKey: ['artifact-versions', openSubject],
    queryFn: () => artifactApi.versions(openSubject ?? ''),
    enabled: openSubject != null,
  })

  if (openSubject != null) {
    const row: ArtifactSubjectRow | undefined = subjectsQ.data?.subjects.find(
      s => s.subject === openSubject,
    )
    return (
      <div className="p-3 pb-20">
        <button
          type="button"
          onClick={() => setOpenSubject(null)}
          className="mb-2 flex items-center gap-1 text-[12px] text-slate-400"
        >
          <ArrowLeft className="h-3.5 w-3.5" /> 全部档案
        </button>
        <div className="mb-2 flex items-center justify-between">
          <h1 className="text-[15px] font-medium text-slate-200">{openSubject}</h1>
          <a
            href={artifactApi.exportUrl(openSubject)}
            className="flex items-center gap-1 rounded bg-slate-800 px-2 py-1 text-[10px] text-slate-400"
          >
            <Download className="h-3 w-3" /> 导出全史
          </a>
        </div>
        <p className="mb-2 text-[10px] text-slate-600">
          {row ? `${row.count} 个版本 · 最新 v${row.latest_version} · ${row.latest_title}` : ''}
        </p>
        {versionsQ.isPending && (
          <div className="grid place-items-center py-10"><SpinLoading color="primary" /></div>
        )}
        {versionsQ.isError && (
          <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
            {errText(versionsQ.error)}
          </p>
        )}
        <div className="space-y-2">
          {(versionsQ.data?.versions ?? []).map(a => <VersionCard key={a.id} a={a} />)}
        </div>
      </div>
    )
  }

  return (
    <div className="p-3 pb-20">
      <div className="mb-2 flex items-center justify-between">
        <h1 className="flex items-center gap-1.5 text-[15px] font-medium text-slate-200">
          <FileArchive className="h-4 w-4" /> 研究档案
        </h1>
        {!creating && (
          <button
            type="button"
            onClick={() => setCreating(true)}
            className="flex items-center gap-1 rounded bg-sky-500/15 px-2 py-1 text-[11px] text-sky-300"
          >
            <Plus className="h-3 w-3" /> 新建快照
          </button>
        )}
      </div>
      <p className="mb-3 text-[10px] leading-relaxed text-slate-600">
        把一次判断连同它当时的依据冻结成版本化快照（VT 语义：研究比对话活得久）。
        只记录已发生的判断——不生成建议、不荐股。
      </p>

      {creating && <CreateForm onDone={() => setCreating(false)} />}

      {subjectsQ.isPending && (
        <div className="grid place-items-center py-10"><SpinLoading color="primary" /></div>
      )}
      {subjectsQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {errText(subjectsQ.error)}
        </p>
      )}
      {subjectsQ.isSuccess && (subjectsQ.data.subjects ?? []).length === 0 && (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          暂无研究快照 · 点右上「新建快照」把一次判断固化下来
        </div>
      )}
      <div className="space-y-2">
        {(subjectsQ.data?.subjects ?? []).map(s => (
          <button
            key={s.subject}
            type="button"
            onClick={() => setOpenSubject(s.subject)}
            className="w-full rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-left active:bg-slate-800/60"
          >
            <div className="flex items-center gap-2">
              <span className="truncate text-[13px] text-slate-200">{s.subject}</span>
              <span className="ml-auto shrink-0 rounded bg-slate-800 px-1.5 py-0.5 font-mono text-[9px] text-slate-400">
                v{s.latest_version} · {s.count} 版
              </span>
            </div>
            {s.latest_title && (
              <p className="mt-0.5 truncate text-[10px] text-slate-500">{s.latest_title}</p>
            )}
            <p className="mt-0.5 text-[9px] text-slate-600">最近更新 {fmtTime(s.latest_created_at)}</p>
          </button>
        ))}
      </div>
    </div>
  )
}
