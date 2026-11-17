import { useMemo, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Archive, ArchiveRestore, ChevronDown, ChevronRight, Trash2 } from 'lucide-react'
import { Dialog, PullToRefresh, SpinLoading, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import { signalApi } from '../api/signals'
import type { CustomSignal, SignalCondition } from '../api/signals'

// 信号库页（mobile-signals 票）：桌面 custom/signals 的移动形态。
// 取舍：查看 + 归档/恢复 + 删除；多条件构建器留在桌面（重表单低频）。
// 语义要点（后端 CustomSignalTspController）：
//  - archived 是可逆标记位——隐藏于信号库/选择器，但引用它的策略/监控照常
//    编译注入（归档≠停用），UI 用「归档」而非「删除」措辞如实反映；
//  - enabled 是策略取用的启用位，与 archived 独立；
//  - created_at 倒序（服务端排）；旧定义无 created_at 时沉底（如实）。
// 条件表达式渲染成一行可读文本（左字段[前 N 日] 操作符 右值/字段）。

const KIND_META: Record<string, { label: string; cls: string }> = {
  entry: { label: '入场', cls: 'border-sky-500/40 bg-sky-500/15 text-sky-400' },
  exit: { label: '出场', cls: 'border-amber-500/40 bg-amber-500/15 text-amber-400' },
  both: { label: '出入通用', cls: 'border-slate-600/40 bg-slate-600/15 text-slate-400' },
}

const OP_LABEL: Record<string, string> = {
  '>': '>', '<': '<', '>=': '≥', '<=': '≤', '==': '=', '!=': '≠',
  cross_up: '上穿', cross_down: '下穿',
}

function condText(c: SignalCondition, labelOf: (k: string) => string): string {
  const left = `${labelOf(c.left)}${c.leftDays ? `（${c.leftDays}日前）` : ''}`
  const right = typeof c.right === 'number'
    ? String(c.right)
    : c.right.startsWith('field:')
      ? `${labelOf(c.right.slice(6))}${c.rightDays ? `（${c.rightDays}日前）` : ''}`
      : String(c.right)
  return `${left} ${OP_LABEL[c.op] ?? c.op} ${right}`
}

function fmtTime(iso?: string | null): string {
  if (!iso) return ''
  // created_at 由服务端 now() 生成（本地时刻无 Z）——原样截断不猜时区
  return iso.replace('T', ' ').slice(0, 16)
}

export default function SignalsPage() {
  const qc = useQueryClient()
  const [showArchived, setShowArchived] = useState(false)
  const [expanded, setExpanded] = useState<string | null>(null)
  const [busy, setBusy] = useState<string | null>(null)

  const listQ = useQuery({ queryKey: ['signals'], queryFn: signalApi.list })
  const optionsQ = useQuery({ queryKey: ['signals-options'], queryFn: signalApi.options, staleTime: 300_000 })

  const labelOf = useMemo(() => {
    const map = new Map((optionsQ.data?.fields ?? []).map(f => [f.key, f.label]))
    return (k: string) => map.get(k) ?? k
  }, [optionsQ.data])

  const all = listQ.data?.signals ?? []
  const visible = showArchived ? all : all.filter(s => !s.archived)
  const archivedCount = all.filter(s => s.archived).length

  const invalidate = () => void qc.invalidateQueries({ queryKey: ['signals'] })

  const toggleArchive = async (s: CustomSignal) => {
    if (busy) return
    setBusy(s.id)
    try {
      if (s.archived) await signalApi.unarchive(s.id)
      else await signalApi.archive(s.id)
      Toast.show({ content: s.archived ? '已恢复' : '已归档（引用它的策略照常生效）', duration: 2000 })
      invalidate()
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '操作失败，请稍后重试',
        position: 'top',
      })
    } finally {
      setBusy(null)
    }
  }

  const onDelete = async (s: CustomSignal) => {
    const ok = await Dialog.confirm({
      content: `删除信号「${s.name}」？此操作不可恢复，引用它的策略将失去该条件。`,
    })
    if (!ok) return
    setBusy(s.id)
    try {
      await signalApi.remove(s.id)
      Toast.show({ content: '信号已删除' })
      invalidate()
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '删除失败，请稍后重试',
        position: 'top',
      })
    } finally {
      setBusy(null)
    }
  }

  return (
    <PullToRefresh onRefresh={async () => { await listQ.refetch() }}>
      <div className="mb-3 flex items-center justify-between px-1">
        <p className="text-[11px] text-slate-500">
          {all.length - archivedCount} 个在用{archivedCount > 0 ? ` · ${archivedCount} 个已归档` : ''}
          {' · 策略/回测/监控统一取用'}
        </p>
        {archivedCount > 0 && (
          <button
            type="button"
            onClick={() => setShowArchived(v => !v)}
            className="shrink-0 rounded border border-slate-700 px-2 py-0.5 text-[11px] text-slate-400 active:bg-slate-800"
          >
            {showArchived ? '隐藏归档' : '显示归档'}
          </button>
        )}
      </div>

      {listQ.isPending && <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>}
      {listQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {listQ.error?.message ?? '加载失败'}
        </p>
      )}
      {listQ.isSuccess && visible.length === 0 && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          {all.length === 0 ? '信号库为空 · 新建/编辑信号请用桌面端' : '当前无在用信号（归档的已隐藏）'}
        </p>
      )}

      <ul className="space-y-2">
        {visible.map(s => {
          const open = expanded === s.id
          const kind = KIND_META[s.kind]
          return (
            <li
              key={s.id}
              className={`rounded-xl border bg-slate-900/60 p-3 ${
                s.archived ? 'border-slate-800/60 opacity-60' : 'border-slate-800'
              }`}
            >
              <div className="flex items-start justify-between gap-2">
                <button
                  type="button"
                  onClick={() => setExpanded(open ? null : s.id)}
                  className="flex min-w-0 flex-1 items-center gap-1.5 text-left"
                  aria-label={`展开 ${s.name}`}
                >
                  <span className="shrink-0 text-slate-500">
                    {open ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                  </span>
                  <span className="min-w-0">
                    <span className="block truncate text-sm font-medium text-slate-100">{s.name}</span>
                    <span className="mt-0.5 block truncate font-mono text-[10px] text-slate-600">{s.id}</span>
                  </span>
                </button>
                <div className="flex shrink-0 items-center gap-1.5">
                  {kind && (
                    <span className={`rounded border px-1.5 py-0.5 text-[10px] leading-none ${kind.cls}`}>
                      {kind.label}
                    </span>
                  )}
                  <span
                    className={`rounded border px-1.5 py-0.5 text-[10px] leading-none ${
                      s.enabled
                        ? 'border-emerald-500/40 bg-emerald-500/15 text-emerald-400'
                        : 'border-slate-600/40 bg-slate-600/15 text-slate-500'
                    }`}
                  >
                    {s.enabled ? '启用' : '停用'}
                  </span>
                  {s.archived && (
                    <span className="rounded border border-slate-600/40 bg-slate-700/40 px-1.5 py-0.5 text-[10px] leading-none text-slate-400">
                      已归档
                    </span>
                  )}
                </div>
              </div>

              {open && (
                <div className="mt-2 space-y-2 border-t border-slate-800/80 pt-2">
                  <div className="space-y-1">
                    {s.conditions.map((c, i) => (
                      <p key={i} className="rounded bg-slate-950/60 px-2 py-1 font-mono text-[11px] text-slate-300">
                        <span className="mr-1.5 text-slate-600">{i + 1}.</span>
                        {condText(c, labelOf)}
                      </p>
                    ))}
                  </div>
                  <div className="flex flex-wrap gap-x-3 gap-y-1 text-[10px] text-slate-500">
                    {s.timeframe && <span>周期 {s.timeframe === 'intraday' ? '分时' : '日线'}</span>}
                    {s.min_bars != null && <span>最少 {s.min_bars} 根K</span>}
                    {s.created_at && <span>建于 {fmtTime(s.created_at)}</span>}
                    {s.archived_at && <span>归档于 {fmtTime(s.archived_at)}</span>}
                  </div>
                  <div className="flex gap-2 pt-1">
                    <button
                      type="button"
                      disabled={busy === s.id}
                      onClick={() => void toggleArchive(s)}
                      className="flex items-center gap-1 rounded border border-slate-700 px-2.5 py-1 text-[11px] text-slate-300 active:bg-slate-800 disabled:opacity-50"
                    >
                      {s.archived ? <ArchiveRestore size={12} /> : <Archive size={12} />}
                      {s.archived ? '恢复' : '归档'}
                    </button>
                    <button
                      type="button"
                      disabled={busy === s.id}
                      onClick={() => void onDelete(s)}
                      className="flex items-center gap-1 rounded border border-rose-500/30 px-2.5 py-1 text-[11px] text-rose-400 active:bg-rose-500/10 disabled:opacity-50"
                    >
                      <Trash2 size={12} />
                      删除
                    </button>
                  </div>
                </div>
              )}
            </li>
          )
        })}
      </ul>

      <p className="mt-3 px-1 text-[10px] leading-relaxed text-slate-600">
        归档是可逆标记：仅在信号库 / 选择器隐藏，引用它的策略、回测、监控照常计算。新建与条件编辑请用桌面端。
      </p>
    </PullToRefresh>
  )
}
