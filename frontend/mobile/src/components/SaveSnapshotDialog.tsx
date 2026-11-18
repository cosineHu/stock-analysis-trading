import { useEffect, useState } from 'react'
import { TextArea } from 'antd-mobile'
import { artifactApi } from '../api/artifacts'
import type { ResearchArtifact } from '../api/artifacts'
import { ApiError } from '../api/client'

// 「存为研究快照」共享组件（M12-P2.5 三源一键固化票）：助手/日报/研究三个
// 源面的助手产出 → 一键预填研究快照表单（source 锁定为来源值——溯源诚实；
// subject 可改——同一主题的多次判断自动归入同 subject 版本序列）。
// context（阶段/自选数/数据日）仍由服务端固化时刻自动采集，前端不采集。

const SOURCE_LABEL: Record<ResearchArtifact['source'], string> = {
  research: '研究',
  assistant: '助手',
  daily: '日报',
  manual: '手动',
}

export interface SnapshotPrefill {
  source: ResearchArtifact['source']
  /** 预填主题（可改；助手/研究源常为空——用户填标的或主题词） */
  subject: string
  title: string
  conclusion: string
  /** 自动采集的证据条（工具足迹/披露五元组——固化时刻一并冻结，空=无） */
  evidence?: { kind: string; ref: string }[]
  /** 自动探测的缺失证据（如日报五元组缺项——missing evidence visible） */
  missing?: string[]
}

export function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

export default function SaveSnapshotDialog({
  prefill,
  onClose,
}: {
  prefill: SnapshotPrefill | null
  onClose: () => void
}) {
  const [subject, setSubject] = useState('')
  const [title, setTitle] = useState('')
  const [conclusion, setConclusion] = useState('')
  const [error, setError] = useState('')
  const [submitting, setSubmitting] = useState(false)
  const [done, setDone] = useState(false)

  // prefill 变化（每次打开）时重置表单
  useEffect(() => {
    if (prefill) {
      setSubject(prefill.subject)
      setTitle(prefill.title)
      setConclusion(prefill.conclusion)
      setError('')
      setDone(false)
      setSubmitting(false)
    }
  }, [prefill])

  if (!prefill) return null

  const submit = async () => {
    setError('')
    if (!subject.trim() || !conclusion.trim()) {
      setError('主题与结论必填')
      return
    }
    setSubmitting(true)
    try {
      await artifactApi.create({
        subject: subject.trim(),
        title: title.trim(),
        source: prefill.source,
        conclusion: conclusion.trim(),
        evidence: prefill.evidence ?? [],
        missing: prefill.missing ?? [],
      })
      setDone(true)
      setTimeout(onClose, 900)
    } catch (e) {
      setError(errText(e))
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <div className="fixed inset-0 z-50 flex items-end bg-black/60" onClick={onClose}>
      <div
        className="max-h-[85vh] w-full overflow-y-auto rounded-t-2xl border-t border-slate-700 bg-slate-900 p-4"
        onClick={e => e.stopPropagation()}
      >
        <div className="mb-2 flex items-center gap-2">
          <h2 className="text-[14px] font-medium text-slate-200">存为研究快照</h2>
          <span className="rounded bg-slate-800 px-1.5 py-0.5 text-[9px] text-slate-400">
            来源：{SOURCE_LABEL[prefill.source]}
          </span>
          <button type="button" onClick={onClose} className="ml-auto text-[12px] text-slate-500">
            关闭
          </button>
        </div>

        {done ? (
          <p className="py-8 text-center text-[13px] text-emerald-400">
            已固化 ✓ 可在「我的 → 研究档案」回看与导出
          </p>
        ) : (
          <>
            <input
              value={subject}
              onChange={e => setSubject(e.target.value)}
              placeholder="主题（标的代码或主题词，同主题自动归版本序列）"
              className="mb-2 w-full rounded-lg border border-slate-800 bg-slate-800/40 px-2.5 py-1.5 text-[12px] text-slate-200 placeholder:text-slate-600"
            />
            <input
              value={title}
              onChange={e => setTitle(e.target.value)}
              placeholder="标题（可选）"
              className="mb-2 w-full rounded-lg border border-slate-800 bg-slate-800/40 px-2.5 py-1.5 text-[12px] text-slate-200 placeholder:text-slate-600"
            />
            <TextArea
              value={conclusion}
              onChange={v => setConclusion(v)}
              rows={6}
              className="mb-2 rounded-lg border border-slate-800 bg-slate-800/40 px-2 py-1.5 text-[12px] text-slate-200"
            />
            {error && <p className="mb-2 text-[11px] text-rose-400">{error}</p>}
            <button
              type="button"
              disabled={submitting}
              onClick={submit}
              className="w-full rounded-lg bg-sky-500/20 py-2 text-[13px] text-sky-300 active:bg-sky-500/30 disabled:opacity-50"
            >
              {submitting ? '固化中…' : '固化快照'}
            </button>
            <p className="mt-1.5 text-[9px] leading-relaxed text-slate-600">
              环境快照由服务端在固化时刻自动采集
              {(prefill.evidence?.length ?? 0) > 0 && `；自动携带 ${prefill.evidence!.length} 条证据`}
              {(prefill.missing?.length ?? 0) > 0 && `；${prefill.missing!.length} 项缺失证据如实记录`}
              ；快照不可删改；来源随预填锁定（溯源诚实）。
            </p>
          </>
        )}
      </div>
    </div>
  )
}
