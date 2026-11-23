// AI 报告历史共享块（M89）：个股研报（STOCK kind）/ 财务解读（FINANCIAL kind）
// / 复盘简报（MARKET_RECAP kind）三类存档在移动端形态一致——「生成完可存 +
// 折叠历史列表（tap 展开全文 + 删除）」。三面此前各写一份（M64 复盘在
// DailyPage、M73 个股在本页），M89 抽成共享件，避免第四份拷贝。
//
// 红线：报告是历史存档快照，不回流任何决策面；删除是本人权限（后端 owner
// 校验，他人/不存在同 404 不泄漏存在性）；列表按后端 owner 过滤后的结果直出，
// 前端不再二次过滤 owner（没有 owner 字段可用，也不该有）。

import { useState } from 'react'
import type { ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Toast } from 'antd-mobile'
import Markdown from './Markdown'

/** 三类报告的最小公共形状（各 kind 的额外字段由调用方自行消费）。 */
export interface ReportRow {
  id?: string
  /** 报告数据日（复盘/个股有；财务 kind 无此键 → 回落 created_at） */
  as_of?: string
  created_at?: string
  content?: string
  summary?: string
}

export interface ReportApi {
  reports: () => Promise<{ reports: ReportRow[] }>
  /** 各 kind 的 save 载荷字段不同，公共契约只钉 content 必填 + 其余任意附加键。 */
  save: (report: { content: string } & Record<string, unknown>) => Promise<unknown>
  remove: (id: string) => Promise<unknown>
}

/**
 * 单条报告：折叠行（时间 + 可选 summary 摘要行）→ 展开 Markdown 正文 + 删除。
 * 时间优先 as_of（数据日，业务含义更强），缺则 created_at 截到分钟。
 */
export function ReportHistoryRow({
  report,
  badge,
  remove,
  onDeleted,
}: {
  report: ReportRow
  /** 左侧小徽章文案（kind/数据日），调用方决定语义 */
  badge: string
  /** 删除通道（调用方的 api.remove——显式传入，不用模块级可变状态） */
  remove: (id: string) => Promise<unknown>
  onDeleted: () => void
}) {
  const [open, setOpen] = useState(false)
  const [deleting, setDeleting] = useState(false)
  const stamp = report.created_at?.slice(0, 16).replace('T', ' ') ?? ''
  return (
    <div className="rounded-lg border border-slate-800 bg-slate-900/60">
      <button
        type="button"
        onClick={() => setOpen(v => !v)}
        className="flex w-full items-center gap-2 px-2.5 py-1.5 text-left"
      >
        <span className="shrink-0 rounded bg-slate-800 px-1.5 py-0.5 text-[9px] text-slate-400">
          {badge}
        </span>
        <span className="min-w-0 flex-1 truncate text-[11px] text-slate-400">
          {report.summary || '（无摘要）'}
        </span>
        <span className="shrink-0 text-[10px] text-slate-600">{stamp}</span>
      </button>
      {open && (
        <div className="border-t border-slate-800/60 px-2.5 py-2">
          {report.summary && (
            <p className="mb-1.5 rounded bg-slate-800/50 px-2 py-1 text-[10px] leading-relaxed text-slate-400">
              {report.summary}
            </p>
          )}
          <div className="max-h-72 overflow-y-auto text-xs">
            <Markdown>{report.content ?? ''}</Markdown>
          </div>
          <button
            type="button"
            disabled={deleting || report.id == null}
            onClick={async () => {
              if (report.id == null) return
              setDeleting(true)
              try {
                await remove(report.id)
                Toast.show({ content: '已删除' })
                onDeleted()
              } catch (e) {
                Toast.show({ content: e instanceof Error ? e.message : '删除失败' })
              } finally {
                setDeleting(false)
              }
            }}
            className="mt-2 rounded border border-rose-500/40 px-2 py-0.5 text-[10px] text-rose-400 active:bg-rose-500/10 disabled:opacity-40"
          >
            {deleting ? '删除中…' : '删除'}
          </button>
        </div>
      )}
    </div>
  )
}

/**
 * 报告历史块：可选「存为报告」按钮（仅在生成完成的正文可用时出现）+
 * 折叠历史列表（默认收起，标题带条数）。queryKey 由调用方给（不同 kind/标的分桶）。
 */export function ReportHistory({
  api,
  queryKey,
  filter,
  saveContent,
  savePayload,
  saveSummary,
  badgeOf,
  emptyHint,
  collapsedLabel,
}: {
  api: ReportApi
  queryKey: unknown[]
  /** 前端分桶谓词（如按 symbol 过滤——后端 store 是按 kind 分文件的，无 symbol 过滤参数） */
  filter?: (r: ReportRow) => boolean
  /** 生成完成的正文（null = 无可存状态，不渲染保存按钮） */
  saveContent: string | null
  /** save 的附加字段（symbol/name/as_of/summary 等） */
  savePayload?: Record<string, unknown>
  saveSummary?: string | null
  /** 行徽章文案（默认用 as_of，缺则「历史」） */
  badgeOf?: (r: ReportRow) => string
  emptyHint: string
  collapsedLabel: string
}): ReactNode {
  const queryClient = useQueryClient()
  const reportsQ = useQuery({ queryKey, queryFn: api.reports, staleTime: 60_000 })
  const [saving, setSaving] = useState(false)
  const [historyOpen, setHistoryOpen] = useState(false)
  const rows = (reportsQ.data?.reports ?? []).filter(r => (filter ? filter(r) : true))

  const save = async () => {
    if (saveContent == null) return
    setSaving(true)
    try {
      await api.save({
        ...(savePayload ?? {}),
        ...(saveSummary ? { summary: saveSummary } : {}),
        content: saveContent,
      })
      setHistoryOpen(true)
      Toast.show({ content: '已存为报告' })
      void queryClient.invalidateQueries({ queryKey })
    } catch (e) {
      Toast.show({ content: e instanceof Error ? e.message : '保存失败' })
    } finally {
      setSaving(false)
    }
  }

  return (
    <div className="mt-2 border-t border-slate-800/60 pt-2">
      {saveContent != null && (
        <button
          type="button"
          disabled={saving}
          onClick={() => void save()}
          className="mb-2 w-full rounded-xl border border-slate-700 py-1.5 text-[11px] text-slate-400 active:bg-slate-800 disabled:opacity-40"
        >
          {saving ? '保存中…' : '存为报告'}
        </button>
      )}
      <button
        type="button"
        onClick={() => setHistoryOpen(v => !v)}
        className="w-full text-center text-[11px] text-slate-500 active:text-slate-300"
      >
        {historyOpen ? `收起${collapsedLabel}` : `${collapsedLabel}${rows.length > 0 ? `（${rows.length}）` : ''}`}
      </button>
      {historyOpen && (
        <div className="mt-1.5 space-y-1.5">
          {rows.length === 0 && (
            <p className="rounded-lg bg-slate-800/40 px-3 py-2 text-[11px] text-slate-500">{emptyHint}</p>
          )}
          {rows.map(r => (
            <ReportHistoryRow
              key={r.id}
              report={r}
              badge={badgeOf ? badgeOf(r) : (r.as_of ?? '历史')}
              remove={api.remove}
              onDeleted={() => void queryClient.invalidateQueries({ queryKey })}
            />
          ))}
        </div>
      )}
    </div>
  )
}
