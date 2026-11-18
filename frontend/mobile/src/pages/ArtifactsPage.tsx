import { useMemo, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { SpinLoading, TextArea } from 'antd-mobile'
import { ArrowLeft, Download, FileArchive, GitCompare, LineChart, Plus } from 'lucide-react'
import { artifactApi } from '../api/artifacts'
import type { ArtifactDraft, ArtifactSubjectRow, ResearchArtifact, RetrospectPayload } from '../api/artifacts'

// 版本对比（M12-P3）：回答「什么变了」——结论变而环境未变=判断漂移，
// 环境变=局面变了，两者性质的复盘不同。纯前端（数据面 P2 已给齐）。

/** 证据集合 diff（按 kind+ref 键；A=旧版，B=新版） */
function diffEvidence(a: ResearchArtifact, b: ResearchArtifact) {
  const key = (e: { kind: string; ref: string }) => `${e.kind}|${e.ref}`
  const aKeys = new Set(a.evidence.map(key))
  const bKeys = new Set(b.evidence.map(key))
  return {
    added: b.evidence.filter(e => !aKeys.has(key(e))),
    removed: a.evidence.filter(e => !bKeys.has(key(e))),
  }
}

/** 两版结论是否实质一致（trim 后全等——不做模糊 diff，诚实二值） */
function conclusionChanged(a: ResearchArtifact, b: ResearchArtifact): boolean {
  return a.conclusion.trim() !== b.conclusion.trim()
}

/** 环境是否变化（phase 或 state 任一变） */
function envChanged(a: ResearchArtifact, b: ResearchArtifact): boolean {
  return a.context.phase !== b.context.phase || a.context.state !== b.context.state
}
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

/** 版本对比区（≥2 版时渲染）：A/B 下拉 + 三段 diff + 性质判定行 */
function CompareSection({ versions }: { versions: ResearchArtifact[] }) {
  // versions 已 version 降序；默认 A=最旧，B=最新
  const oldest = versions[versions.length - 1]!
  const latest = versions[0]!
  const [aId, setAId] = useState(oldest.id)
  const [bId, setBId] = useState(latest.id)
  const a = versions.find(v => v.id === aId) ?? oldest
  const b = versions.find(v => v.id === bId) ?? latest
  const evDiff = useMemo(() => diffEvidence(a, b), [a, b])
  const cChanged = conclusionChanged(a, b)
  const eChanged = envChanged(a, b)

  return (
    <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <h2 className="mb-2 flex items-center gap-1.5 text-[13px] font-medium text-slate-300">
        <GitCompare className="h-3.5 w-3.5" /> 版本对比 · 什么变了
      </h2>
      <div className="mb-2 flex items-center gap-1.5">
        <select
          value={aId}
          onChange={e => setAId(e.target.value)}
          className="flex-1 rounded border border-slate-800 bg-slate-800/40 px-1.5 py-1 text-[11px] text-slate-300"
        >
          {versions.map(v => (
            <option key={v.id} value={v.id}>A · v{v.version}</option>
          ))}
        </select>
        <span className="text-slate-600">→</span>
        <select
          value={bId}
          onChange={e => setBId(e.target.value)}
          className="flex-1 rounded border border-slate-800 bg-slate-800/40 px-1.5 py-1 text-[11px] text-slate-300"
        >
          {versions.map(v => (
            <option key={v.id} value={v.id}>B · v{v.version}</option>
          ))}
        </select>
      </div>

      {/* 性质判定：判断漂移（结论变环境未变）/ 局面变化（环境变） */}
      <div className="mb-2 flex flex-wrap gap-1.5 text-[10px]">
        {cChanged && !eChanged && (
          <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-amber-400">
            判断漂移 · 环境未变结论变
          </span>
        )}
        {eChanged && (
          <span className="rounded bg-sky-500/15 px-1.5 py-0.5 text-sky-400">
            局面变化 · 环境 {a.context.phase ?? '—'}/{a.context.state ?? '—'} →{' '}
            {b.context.phase ?? '—'}/{b.context.state ?? '—'}
          </span>
        )}
        {!cChanged && !eChanged && (
          <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-500">
            两版一致 · 无漂移
          </span>
        )}
        {cChanged && eChanged && (
          <span className="rounded bg-slate-800 px-1.5 py-0.5 text-slate-400">
            环境与结论都变了（局面驱动）
          </span>
        )}
      </div>

      {/* ① 结论对照（A 上 B 下——420px 并排过窄，堆叠标注） */}
      <p className="mb-1 text-[10px] tracking-wider text-slate-500">结论对照</p>
      <div className="mb-1 rounded-lg bg-slate-800/30 p-2">
        <p className="mb-0.5 text-[9px] text-slate-500">A · v{a.version}{a.title ? ` · ${a.title}` : ''}</p>
        <p className="whitespace-pre-wrap text-[11px] leading-relaxed text-slate-400">{a.conclusion}</p>
      </div>
      <div className="rounded-lg bg-slate-800/30 p-2">
        <p className="mb-0.5 text-[9px] text-slate-500">B · v{b.version}{b.title ? ` · ${b.title}` : ''}</p>
        <p className="whitespace-pre-wrap text-[11px] leading-relaxed text-slate-200">{b.conclusion}</p>
      </div>

      {/* ② 证据增删（增绿删红） */}
      <p className="mb-1 mt-2 text-[10px] tracking-wider text-slate-500">证据增删</p>
      {evDiff.added.length === 0 && evDiff.removed.length === 0 ? (
        <p className="text-[10px] text-slate-600">证据面一致</p>
      ) : (
        <div className="space-y-0.5">
          {evDiff.added.map((e, i) => (
            <p key={`a${i}`} className="text-[10px] text-emerald-400">
              + {e.kind} · {e.ref}
            </p>
          ))}
          {evDiff.removed.map((e, i) => (
            <p key={`r${i}`} className="text-[10px] text-rose-400/80">
              − {e.kind} · {e.ref}
            </p>
          ))}
        </div>
      )}
    </section>
  )
}

/**
 * 事后走势卡（M13-P2 判断对账）：subject 为 6 位代码形态时，把「首个快照日
 * 之后的真实走势」与「当时/当前环境」并置——三行式：当时环境（冻结）→
 * 事后事实（计算）→ 免责。红线：只并置事实不评对错不打分，涨跌着色是
 * A 股习惯语义（红涨绿跌）而非判断好坏。
 */
function RetrospectCard({ subject, versions }: { subject: string; versions: ResearchArtifact[] }) {
  // 锚 = 首个快照日（versions 为 version 降序 → 首个判断在数组末位）
  const anchor = versions.length > 0 ? versions[versions.length - 1] : null
  const since = anchor?.context.as_of_date ?? null
  const enabled = /^\d{6}(\.(SH|SZ|BJ))?$/.test(subject.trim()) && since != null
  const q = useQuery({
    queryKey: ['retrospect', subject, since],
    queryFn: () => artifactApi.retrospect(subject.trim(), since!),
    enabled,
    staleTime: 300_000,
  })
  if (!enabled) return null

  const fmtNum = (v: number | null | undefined, digits = 2): string =>
    v == null || Number.isNaN(v) ? '—' : String(Number(v.toFixed(digits)))
  const fmtVol = (v: number | null | undefined): string => {
    if (v == null) return '—'
    if (v >= 1e8) return `${(v / 1e8).toFixed(2)}亿手`
    if (v >= 1e4) return `${(v / 1e4).toFixed(1)}万手`
    return String(Math.round(v))
  }
  const regimeLine = (r: RetrospectPayload['regime_latest']): string =>
    r ? `${r.date} · ${r.phase} / ${r.state} · ${r.score} 分` : '—（环境时序未覆盖）'

  return (
    <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <h2 className="mb-0.5 flex items-center gap-1.5 text-[13px] font-medium text-slate-300">
        <LineChart className="h-3.5 w-3.5" /> 事后走势 · 判断对账
      </h2>
      <p className="mb-2 text-[10px] text-slate-600">
        首个快照日（{since}）之后的真实走势并置——只摆事实，不评对错
      </p>
      {q.isPending && <p className="py-2 text-center text-[11px] text-slate-600">计算事后事实…</p>}
      {q.isError && <p className="text-[11px] text-rose-400/80">{errText(q.error)}</p>}
      {q.data && (
        <>
          <div className="mb-2 space-y-0.5 text-[10px] text-slate-500">
            <p>
              当时环境：{regimeLine(q.data.regime_at_anchor)}
              {anchor && `（快照 v${anchor.version} 冻结）`}
            </p>
            <p>当前环境：{regimeLine(q.data.regime_latest)}</p>
          </div>
          {q.data.facts.days === 0 ? (
            <p className="rounded-lg bg-slate-800/30 p-2 text-[11px] text-slate-500">
              {q.data.facts.note ?? '锚定日之后尚无交易日'}
            </p>
          ) : (
            <div className="grid grid-cols-3 gap-1.5">
              <div className="rounded-lg bg-slate-800/30 px-2 py-1.5">
                <p className="text-[10px] text-slate-500">区间涨跌</p>
                <p className={`font-mono text-[13px] ${(q.data.facts.change_pct ?? 0) >= 0 ? 'text-red-400' : 'text-emerald-400'}`}>
                  {fmtNum(q.data.facts.change_pct)}%
                </p>
              </div>
              <div className="rounded-lg bg-slate-800/30 px-2 py-1.5">
                <p className="text-[10px] text-slate-500">末日收盘</p>
                <p className="font-mono text-[13px] text-slate-200">{fmtNum(q.data.facts.last_close)}</p>
              </div>
              <div className="rounded-lg bg-slate-800/30 px-2 py-1.5">
                <p className="text-[10px] text-slate-500">交易日数</p>
                <p className="font-mono text-[13px] text-slate-200">{q.data.facts.days}</p>
              </div>
              <div className="rounded-lg bg-slate-800/30 px-2 py-1.5">
                <p className="text-[10px] text-slate-500">最高（前复权）</p>
                <p className="font-mono text-[12px] text-slate-200">{fmtNum(q.data.facts.high)}</p>
              </div>
              <div className="rounded-lg bg-slate-800/30 px-2 py-1.5">
                <p className="text-[10px] text-slate-500">最低（前复权）</p>
                <p className="font-mono text-[12px] text-slate-200">{fmtNum(q.data.facts.low)}</p>
              </div>
              <div className="rounded-lg bg-slate-800/30 px-2 py-1.5">
                <p className="text-[10px] text-slate-500">最大回撤</p>
                <p className="font-mono text-[13px] text-amber-400">{fmtNum(q.data.facts.max_drawdown_pct)}%</p>
              </div>
              <div className="col-span-3 rounded-lg bg-slate-800/30 px-2 py-1.5">
                <p className="text-[10px] text-slate-500">量能（首 3 根 → 末 3 根均量）</p>
                <p className="font-mono text-[12px] text-slate-200">
                  {fmtVol(q.data.facts.volume_first3_avg)} → {fmtVol(q.data.facts.volume_last3_avg)}
                </p>
              </div>
            </div>
          )}
          <p className="mt-1.5 text-[9px] leading-relaxed text-slate-600">
            {q.data.disclaimer}{q.data.facts.note ? ` · ${q.data.facts.note}` : ''}
          </p>
        </>
      )}
    </section>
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
          <div className="flex items-center gap-1.5">
            {/* P4 时间锚（M13）：跳环境页定位到首个快照日的市场环境 */}
            {(() => {
              const vs = versionsQ.data?.versions ?? []
              const since = vs.length > 0 ? vs[vs.length - 1].context.as_of_date : null
              return since ? (
                <Link
                  to={`/regime?date=${since}`}
                  className="flex items-center gap-1 rounded bg-slate-800 px-2 py-1 text-[10px] text-slate-400"
                >
                  <LineChart className="h-3 w-3" /> {since} 环境
                </Link>
              ) : null
            })()}
            <a
              href={artifactApi.exportUrl(openSubject)}
              className="flex items-center gap-1 rounded bg-slate-800 px-2 py-1 text-[10px] text-slate-400"
            >
              <Download className="h-3 w-3" /> 导出全史
            </a>
          </div>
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
        {(versionsQ.data?.versions ?? []).length >= 2 && (
          <CompareSection versions={versionsQ.data!.versions} />
        )}
        {/* 事后走势（M13-P2）：标的形态 subject + 快照 as_of 在才启用；非标的主题不渲染 */}
        {versionsQ.data && versionsQ.data.versions.length > 0 && (
          <RetrospectCard subject={openSubject} versions={versionsQ.data.versions} />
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
