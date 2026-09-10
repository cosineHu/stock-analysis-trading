import { useMemo, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Loader2, Plus, RefreshCw, Sparkles } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { cn } from '@/lib/cn'
import {
  AiEventsApiError,
  aiEventsApi,
  aiEventsQK,
  type CalendarEvent,
} from './api'

/** 北京时间今日（YYYY-MM-DD，与后端调度窗口同域）。 */
function todayCN(): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date())
}

function errText(e: unknown): string {
  if (e instanceof AiEventsApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

function fmtDay(iso: string): string {
  return iso.slice(5)
}

// ===== 页面 =====

export function AiEventsPage() {
  const queryClient = useQueryClient()
  const [windowStart, setWindowStart] = useState(() => todayCN())
  const [windowEnd, setWindowEnd] = useState(() => {
    const d = new Date(Date.now() + 90 * 86_400_000)
    return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(d)
  })
  const [selectedId, setSelectedId] = useState<string | null>(null)

  const calendarQuery = useQuery({
    queryKey: [aiEventsQK, 'calendar', windowStart, windowEnd],
    queryFn: () => aiEventsApi.calendar(windowStart, windowEnd),
  })

  const events = useMemo(() => calendarQuery.data?.events ?? [], [calendarQuery.data])
  const benchmark = calendarQuery.data?.benchmark_today

  return (
    <div className="flex h-full flex-col">
      <PageHeader
        title="事件日历"
        subtitle="财报披露窗口（规则）+ 手工录入事件（以官方公布为准）+ 盘前风向标 + AI 影响分析"
        right={
          <button
            type="button"
            onClick={() => queryClient.invalidateQueries({ queryKey: [aiEventsQK] })}
            className="inline-flex items-center gap-1.5 rounded-btn border border-border px-2.5 py-1.5 text-xs text-secondary hover:bg-surface/60"
          >
            <RefreshCw className="h-3.5 w-3.5" /> 刷新
          </button>
        }
      />

      {benchmark && !benchmark.available && (
        <div className="mx-4 mt-3 rounded-lg border border-warning/30 bg-warning/10 px-3 py-2 text-xs text-warning">
          盘前风向标：{benchmark.note}
        </div>
      )}

      <div className="flex min-h-0 flex-1 gap-4 overflow-hidden px-4 py-3">
        {/* 左：事件时间线 + 录入表单 */}
        <div className="flex w-[340px] shrink-0 flex-col gap-3 overflow-y-auto">
          <ManualEntryForm
            onCreated={(id) => {
              queryClient.invalidateQueries({ queryKey: [aiEventsQK] })
              setSelectedId(id)
            }}
          />
          {calendarQuery.isLoading ? (
            <div className="flex items-center justify-center py-10 text-sm text-muted">
              <Loader2 className="mr-2 h-4 w-4 animate-spin" /> 加载中…
            </div>
          ) : calendarQuery.isError ? (
            <div className="rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
              {errText(calendarQuery.error)}
            </div>
          ) : events.length === 0 ? (
            <EmptyState title="窗口内无事件" hint="调整查询区间，或在左侧录入手工事件。" />
          ) : (
            <div className="space-y-2">
              {events.map((event) => (
                <EventCard
                  key={event.id}
                  event={event}
                  active={selectedId === event.id}
                  onClick={() => setSelectedId(event.id)}
                />
              ))}
            </div>
          )}
        </div>

        {/* 右：事件详情 / AI 分析 */}
        <div className="min-w-0 flex-1 overflow-y-auto">
          {selectedId ? (
            <EventDetailPanel eventId={selectedId} />
          ) : (
            <EmptyState
              title="选择一个事件"
              hint="左侧选择事件查看详情，并可触发 AI 影响分析（结构化评估 + 披露五元组）。"
            />
          )}
        </div>
      </div>
      <div className="mx-4 mb-2 flex items-center gap-2 text-xs text-muted">
        <span>区间</span>
        <input
          type="date"
          value={windowStart}
          onChange={(e) => setWindowStart(e.target.value)}
          className="rounded-btn border border-border bg-surface px-2 py-1 text-xs text-foreground"
        />
        <span>~</span>
        <input
          type="date"
          value={windowEnd}
          onChange={(e) => setWindowEnd(e.target.value)}
          className="rounded-btn border border-border bg-surface px-2 py-1 text-xs text-foreground"
        />
      </div>
    </div>
  )
}

// ===== 事件卡片 =====

function EventCard({
  event,
  active,
  onClick,
}: {
  event: CalendarEvent
  active: boolean
  onClick: () => void
}) {
  const isRule = event.source === 'rule'
  return (
    <button
      type="button"
      onClick={onClick}
      className={cn(
        'w-full rounded-xl border px-3 py-2.5 text-left transition-colors',
        active
          ? 'border-accent/50 bg-accent/10'
          : 'border-border bg-surface/60 hover:border-accent/30',
      )}
    >
      <div className="flex items-center justify-between gap-2">
        <span className="truncate text-sm font-medium text-foreground">{event.title}</span>
        <span
          className={cn(
            'inline-flex shrink-0 rounded-full border px-1.5 py-px text-[10px]',
            isRule ? 'border-accent/30 bg-accent/10 text-accent' : 'border-border bg-surface text-secondary',
          )}
        >
          {isRule ? '规则' : '手工'}
        </span>
      </div>
      <div className="mt-1 text-[11px] text-muted">
        {fmtDay(event.start)} ~ {fmtDay(event.end)}
        {event.scope ? ` · ${event.scope}` : ''}
      </div>
    </button>
  )
}

// ===== 手工录入表单（ADMIN；非 ADMIN 后端 EVT-403 原样展示） =====

function ManualEntryForm({ onCreated }: { onCreated: (id: string) => void }) {
  const queryClient = useQueryClient()
  const [title, setTitle] = useState('')
  const [date, setDate] = useState('')
  const [scope, setScope] = useState('')
  const [error, setError] = useState<string | null>(null)

  const mutation = useMutation({
    mutationFn: () => aiEventsApi.createManual({ title, date, scope: scope || undefined }),
    onSuccess: (created) => {
      setTitle('')
      setScope('')
      setError(null)
      queryClient.invalidateQueries({ queryKey: [aiEventsQK] })
      onCreated(created.id)
    },
    onError: (e) => setError(errText(e)),
  })

  return (
    <div className="rounded-xl border border-border bg-surface/60 p-3">
      <div className="mb-2 flex items-center gap-1.5 text-xs font-medium text-secondary">
        <Plus className="h-3.5 w-3.5" /> 录入手工事件（ADMIN）
      </div>
      <div className="space-y-2">
        <input
          value={title}
          onChange={(e) => setTitle(e.target.value)}
          placeholder="事件标题（如：美联储议息会议）"
          className="w-full rounded-btn border border-border bg-surface px-2.5 py-1.5 text-xs text-foreground placeholder:text-muted"
        />
        <div className="flex gap-2">
          <input
            type="date"
            value={date}
            onChange={(e) => setDate(e.target.value)}
            className="flex-1 rounded-btn border border-border bg-surface px-2.5 py-1.5 text-xs text-foreground"
          />
          <input
            value={scope}
            onChange={(e) => setScope(e.target.value)}
            placeholder="作用对象（可选）"
            className="w-28 rounded-btn border border-border bg-surface px-2.5 py-1.5 text-xs text-foreground placeholder:text-muted"
          />
        </div>
        <button
          type="button"
          disabled={!title.trim() || !date || mutation.isPending}
          onClick={() => mutation.mutate()}
          className="inline-flex w-full items-center justify-center gap-1.5 rounded-btn border border-accent/40 bg-accent/10 px-2 py-1.5 text-xs text-accent hover:bg-accent/20 disabled:cursor-not-allowed disabled:opacity-40"
        >
          {mutation.isPending && <Loader2 className="h-3.5 w-3.5 animate-spin" />} 录入
        </button>
        {error && <div className="text-[11px] text-danger">{error}</div>}
        <div className="text-[10px] leading-relaxed text-muted">
          外部日程（议息/政策）以官方公布为准录入；本页不预填任何未核验日期。
        </div>
      </div>
    </div>
  )
}

// ===== 事件详情 + AI 分析面板 =====

function EventDetailPanel({ eventId }: { eventId: string }) {
  const queryClient = useQueryClient()
  const detailQuery = useQuery({
    queryKey: [aiEventsQK, 'detail', eventId],
    queryFn: () => aiEventsApi.detail(eventId),
  })
  const [analysisError, setAnalysisError] = useState<string | null>(null)

  const analyzeMutation = useMutation({
    mutationFn: () => aiEventsApi.analyze(eventId),
    onSuccess: () => {
      setAnalysisError(null)
      queryClient.invalidateQueries({ queryKey: [aiEventsQK, 'detail', eventId] })
    },
    onError: (e) => setAnalysisError(errText(e)),
  })

  if (detailQuery.isLoading) {
    return (
      <div className="flex items-center justify-center py-16 text-sm text-muted">
        <Loader2 className="mr-2 h-4 w-4 animate-spin" /> 加载中…
      </div>
    )
  }
  if (detailQuery.isError) {
    return (
      <div className="rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
        {errText(detailQuery.error)}
      </div>
    )
  }

  const detail = detailQuery.data
  if (!detail) return null
  const { event, analysis } = detail
  const verdict = analysis?.verdict ?? null
  const provenance = analysis?.provenance ?? null

  return (
    <div className="space-y-3">
      <div className="rounded-xl border border-border bg-surface/60 px-3 py-2.5">
        <div className="text-sm font-semibold text-foreground">{event.title}</div>
        <div className="mt-1 text-[11px] text-muted">
          {event.start} ~ {event.end}
          {event.scope ? ` · ${event.scope}` : ''} · 来源：{event.source === 'rule' ? '规则生成' : '手工录入'}
        </div>
        {event.note && <div className="mt-1 text-xs text-secondary">{event.note}</div>}
      </div>

      <button
        type="button"
        disabled={analyzeMutation.isPending}
        onClick={() => analyzeMutation.mutate()}
        className="inline-flex items-center gap-1.5 rounded-btn border border-accent/40 bg-accent/10 px-3 py-1.5 text-xs text-accent hover:bg-accent/20 disabled:cursor-not-allowed disabled:opacity-40"
      >
        {analyzeMutation.isPending ? (
          <Loader2 className="h-3.5 w-3.5 animate-spin" />
        ) : (
          <Sparkles className="h-3.5 w-3.5" />
        )}
        {analysis?.verdict ? '重新分析' : 'AI 影响分析'}
      </button>
      {analysisError && (
        <div className="rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
          {analysisError}
        </div>
      )}

      {verdict ? (
        <div className="rounded-xl border border-border bg-surface/60 p-3">
          <div className="flex items-center gap-2">
            <span
              className={cn(
                'rounded-full border px-2 py-px text-[11px] font-medium',
                verdict.direction === '利好'
                  ? 'border-bull/40 bg-bull/10 text-bull'
                  : verdict.direction === '利空'
                    ? 'border-bear/40 bg-bear/10 text-bear'
                    : 'border-border bg-surface text-secondary',
              )}
            >
              {verdict.direction ?? '—'}
            </span>
            {typeof verdict.intensity === 'number' && (
              <span className="text-[11px] text-secondary">力度 {verdict.intensity}/5</span>
            )}
            {verdict.confidence && (
              <span className="text-[11px] text-muted">置信度 {verdict.confidence}</span>
            )}
          </div>
          {verdict.logic_chain && (
            <div className="mt-2 whitespace-pre-wrap break-words text-xs leading-relaxed text-foreground">
              {verdict.logic_chain}
            </div>
          )}
          {(verdict.beneficiary_sectors?.length ?? 0) > 0 && (
            <div className="mt-2 text-[11px] text-bull">
              受益：{verdict.beneficiary_sectors?.join('、')}
            </div>
          )}
          {(verdict.adverse_sectors?.length ?? 0) > 0 && (
            <div className="mt-1 text-[11px] text-bear">
              受损：{verdict.adverse_sectors?.join('、')}
            </div>
          )}
          {provenance && (
            <div className="mt-2.5 border-t border-border/40 pt-2 text-[10px] leading-relaxed text-muted">
              数据覆盖率 {(100 * (provenance.data_coverage ?? 0)).toFixed(0)}% · 置信度{' '}
              {provenance.confidence ?? '—'} · {provenance.generated_at?.slice(0, 19).replace('T', ' ')} · 模型{' '}
              {provenance.model ?? '—'}
              <br />
              {provenance.risk_notice}
            </div>
          )}
        </div>
      ) : (
        <div className="text-xs text-muted">尚未生成 AI 影响分析——点击上方按钮触发。</div>
      )}

      <EarningsProbe />
    </div>
  )
}

/** 个股级预约披露探针（票 M8-01b 东财源；输入日期查当日预约/实际披露清单）。 */
function EarningsProbe() {
  const [date, setDate] = useState('')
  const query = useQuery({
    queryKey: [aiEventsQK, 'earnings', date],
    queryFn: () => aiEventsApi.earningsByDate(date),
    enabled: /^\d{4}-\d{2}-\d{2}$/.test(date),
  })

  return (
    <div className="rounded-xl border border-border bg-surface/40 p-3">
      <div className="mb-2 text-xs font-medium text-secondary">个股预约披露（东财源）</div>
      <input
        type="date"
        value={date}
        onChange={(e) => setDate(e.target.value)}
        className="w-40 rounded-btn border border-border bg-surface px-2.5 py-1.5 text-xs text-foreground"
      />
      {query.isFetching && (
        <div className="mt-2 flex items-center gap-1.5 text-xs text-muted">
          <Loader2 className="h-3.5 w-3.5 animate-spin" /> 查询中…
        </div>
      )}
      {query.isError && <div className="mt-2 text-[11px] text-danger">{errText(query.error)}</div>}
      {query.data && (
        <div className="mt-2">
          {query.data.degraded ? (
            <div className="text-[11px] text-warning">{query.data.note}</div>
          ) : query.data.items.length === 0 ? (
            <div className="text-[11px] text-muted">该日无预约/实际披露记录。</div>
          ) : (
            <table className="w-full border-collapse text-[11px]">
              <thead>
                <tr className="border-b border-border/60 text-muted">
                  <th className="py-1 text-left font-medium">代码</th>
                  <th className="py-1 text-left font-medium">名称</th>
                  <th className="py-1 text-left font-medium">报告期</th>
                  <th className="py-1 text-left font-medium">预约日</th>
                  <th className="py-1 text-left font-medium">状态</th>
                </tr>
              </thead>
              <tbody>
                {query.data.items.slice(0, 20).map((row) => (
                  <tr key={row.secucode ?? row.symbol} className="border-b border-border/30">
                    <td className="py-1">{row.symbol}</td>
                    <td className="py-1">{row.name}</td>
                    <td className="py-1">{row.report_name}</td>
                    <td className="py-1">{row.appoint_date}</td>
                    <td className={cn('py-1', row.is_published ? 'text-bull' : 'text-warning')}>
                      {row.is_published ? '已披露' : '预约'}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      )}
    </div>
  )
}
