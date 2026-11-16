import { useMemo, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowLeft, CalendarDays, ChevronDown, ChevronUp, Plus, RefreshCw, Sparkles } from 'lucide-react'
import { Button, SpinLoading, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import {
  eventsApi,
  type CalendarEvent,
  type EventProvenance,
  type EventVerdict,
} from '../api/events'
import { authApi } from '../api/auth'
import { cnDateTimeFromUtc } from '../lib/format'

// 事件日历页（M9 票05，桌面 ai-events 全功能移动布局 /m/events）：
//   日历时间线（规则/手工徽标 + 区间双日期）→ 点击进详情（事件信息 + 「AI 影响分析」
//   + verdict 渲染：direction 徽标/logic_chain/受益受损/五元组页脚）+ 预约披露探针
//   （移动紧凑表格）。桌面双栏在移动端改为「列表 ↔ 详情」钻取切换。
// 后端契约见 api/events.ts（EventController 裸 Map + COLA 失败信封，client.ts 解包）。

/** 北京时间今日（YYYY-MM-DD，与后端调度窗口同域） */
function todayCN(): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date())
}

function plusDaysCN(days: number): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(
    new Date(Date.now() + days * 86_400_000),
  )
}

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

function fmtDay(iso: string): string {
  return iso.slice(5)
}

export default function EventsPage() {
  const queryClient = useQueryClient()
  const [windowStart, setWindowStart] = useState(() => todayCN())
  const [windowEnd, setWindowEnd] = useState(() => plusDaysCN(90))
  const [selectedId, setSelectedId] = useState<string | null>(null)

  const calendarQuery = useQuery({
    queryKey: ['events', 'calendar', windowStart, windowEnd],
    queryFn: () => eventsApi.calendar(windowStart, windowEnd),
  })

  const events = useMemo(() => calendarQuery.data?.events ?? [], [calendarQuery.data])
  const benchmark = calendarQuery.data?.benchmark_today

  if (selectedId) {
    return (
      <EventDetailView
        eventId={selectedId}
        onBack={() => {
          setSelectedId(null)
          void queryClient.invalidateQueries({ queryKey: ['events'] })
        }}
      />
    )
  }

  return (
    <div className="space-y-3">
      {/* 区间双日期 + 刷新 */}
      <div className="flex items-center gap-2 rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2">
        <CalendarDays className="h-4 w-4 shrink-0 text-slate-500" />
        <input
          type="date"
          value={windowStart}
          onChange={e => setWindowStart(e.target.value)}
          className="min-w-0 flex-1 rounded-lg border border-slate-700 bg-slate-900 px-2 py-1 text-xs text-slate-100"
        />
        <span className="text-xs text-slate-500">~</span>
        <input
          type="date"
          value={windowEnd}
          onChange={e => setWindowEnd(e.target.value)}
          className="min-w-0 flex-1 rounded-lg border border-slate-700 bg-slate-900 px-2 py-1 text-xs text-slate-100"
        />
        <button
          type="button"
          aria-label="刷新"
          onClick={() => void queryClient.invalidateQueries({ queryKey: ['events'] })}
          className="shrink-0 rounded-lg border border-slate-700 p-1.5 text-slate-400 active:bg-slate-800"
        >
          <RefreshCw className="h-3.5 w-3.5" />
        </button>
      </div>

      {/* 盘前风向标不可用提示（available=true 时 note 为原始快照 JSON，不渲染） */}
      {benchmark && !benchmark.available && (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-400">
          盘前风向标：{benchmark.note}
        </div>
      )}

      <ManualEntryForm
        onCreated={id => {
          void queryClient.invalidateQueries({ queryKey: ['events'] })
          setSelectedId(id)
        }}
      />

      {calendarQuery.isPending ? (
        <div className="flex items-center justify-center gap-2 py-10 text-sm text-slate-400">
          <SpinLoading style={{ '--size': '18px' }} /> 加载中…
        </div>
      ) : calendarQuery.isError ? (
        <div className="rounded-xl border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-400">
          {errText(calendarQuery.error)}
        </div>
      ) : events.length === 0 ? (
        <div className="py-10 text-center text-xs leading-relaxed text-slate-500">
          窗口内无事件
          <br />
          调整查询区间；手工事件仅 ADMIN 可录入。
        </div>
      ) : (
        <div className="space-y-2">
          {events.map(event => (
            <EventCard key={event.id} event={event} onClick={() => setSelectedId(event.id)} />
          ))}
        </div>
      )}
    </div>
  )
}

// ===== 事件卡片（时间线项） =====

function EventCard({ event, onClick }: { event: CalendarEvent; onClick: () => void }) {
  const isRule = event.source === 'rule'
  return (
    <button
      type="button"
      onClick={onClick}
      className="w-full rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2.5 text-left active:border-sky-500/40 active:bg-slate-800/60"
    >
      <div className="flex items-center justify-between gap-2">
        <span className="truncate text-sm font-medium text-slate-100">{event.title}</span>
        <span
          className={
            isRule
              ? 'inline-flex shrink-0 rounded-full border border-sky-500/40 bg-sky-500/10 px-1.5 py-px text-[10px] text-sky-400'
              : 'inline-flex shrink-0 rounded-full border border-slate-700 bg-slate-800 px-1.5 py-px text-[10px] text-slate-400'
          }
        >
          {isRule ? '规则' : '手工'}
        </span>
      </div>
      <div className="mt-1 text-[11px] text-slate-500">
        {fmtDay(event.start)} ~ {fmtDay(event.end)}
        {event.scope ? ` · ${event.scope}` : ''}
      </div>
    </button>
  )
}

// ===== 手工录入表单（ADMIN；非 ADMIN 后端 EVT-403 原样展示） =====

function ManualEntryForm({ onCreated }: { onCreated: (id: string) => void }) {
  // ADMIN 门（2026-11-16 扫场改进）：后端 EVT-403 fail-closed 在案，USER 角色
  // 直接不渲染表单——点了必被拒的入口不该出现。复用 ['auth','me'] 缓存键。
  const meQuery = useQuery({ queryKey: ['auth', 'me'], queryFn: authApi.me })
  const isAdmin = meQuery.data?.role === 'ADMIN'
  const [open, setOpen] = useState(false)
  const [title, setTitle] = useState('')
  const [date, setDate] = useState('')
  const [scope, setScope] = useState('')
  const [error, setError] = useState<string | null>(null)

  const mutation = useMutation({
    mutationFn: () => eventsApi.createManual({ title, date, scope: scope || undefined }),
    onSuccess: created => {
      setTitle('')
      setScope('')
      setError(null)
      setOpen(false)
      Toast.show({ content: '已录入', position: 'bottom' })
      onCreated(created.id)
    },
    onError: e => setError(errText(e)),
  })

  // 早退置于全部 hooks 之后（条件 hook 违规防御）；me 未加载完也先不渲染
  // （ADMIN 常驻场景下缓存命中即秒显，无感）。
  if (!isAdmin) return null

  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60">
      <button
        type="button"
        onClick={() => setOpen(o => !o)}
        className="flex w-full items-center gap-1.5 px-3 py-2.5 text-xs font-medium text-slate-400"
      >
        <Plus className="h-3.5 w-3.5" />
        <span className="flex-1 text-left">录入手工事件（ADMIN）</span>
        {open ? (
          <ChevronUp className="h-3.5 w-3.5 text-slate-500" />
        ) : (
          <ChevronDown className="h-3.5 w-3.5 text-slate-500" />
        )}
      </button>
      {open && (
        <div className="space-y-2 border-t border-slate-800 px-3 py-2.5">
          <input
            value={title}
            onChange={e => setTitle(e.target.value)}
            placeholder="事件标题（如：美联储议息会议）"
            className="w-full rounded-lg border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-xs text-slate-100 placeholder:text-slate-500"
          />
          <div className="flex gap-2">
            <input
              type="date"
              value={date}
              onChange={e => setDate(e.target.value)}
              className="min-w-0 flex-1 rounded-lg border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-xs text-slate-100"
            />
            <input
              value={scope}
              onChange={e => setScope(e.target.value)}
              placeholder="作用对象（可选）"
              className="w-28 shrink-0 rounded-lg border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-xs text-slate-100 placeholder:text-slate-500"
            />
          </div>
          <Button
            block
            size="small"
            color="primary"
            loading={mutation.isPending}
            disabled={!title.trim() || !date}
            onClick={() => mutation.mutate()}
          >
            录入
          </Button>
          {error && <div className="text-[11px] text-red-400">{error}</div>}
          <div className="text-[10px] leading-relaxed text-slate-500">
            外部日程（议息/政策）以官方公布为准录入；本页不预填任何未核验日期。
          </div>
        </div>
      )}
    </div>
  )
}

// ===== 详情钻取：事件信息 + AI 分析 + 预约披露探针 =====

function EventDetailView({ eventId, onBack }: { eventId: string; onBack: () => void }) {
  const queryClient = useQueryClient()
  const detailQuery = useQuery({
    queryKey: ['events', 'detail', eventId],
    queryFn: () => eventsApi.detail(eventId),
  })
  const [analysisError, setAnalysisError] = useState<string | null>(null)

  const analyzeMutation = useMutation({
    mutationFn: () => eventsApi.analyze(eventId),
    onSuccess: () => {
      setAnalysisError(null)
      void queryClient.invalidateQueries({ queryKey: ['events', 'detail', eventId] })
    },
    onError: e => setAnalysisError(errText(e)),
  })

  return (
    <div className="space-y-3">
      <button
        type="button"
        onClick={onBack}
        className="inline-flex items-center gap-1 text-xs text-slate-400 active:text-slate-200"
      >
        <ArrowLeft className="h-3.5 w-3.5" /> 返回列表
      </button>

      {detailQuery.isPending ? (
        <div className="flex items-center justify-center gap-2 py-10 text-sm text-slate-400">
          <SpinLoading style={{ '--size': '18px' }} /> 加载中…
        </div>
      ) : detailQuery.isError || !detailQuery.data ? (
        <div className="rounded-xl border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-400">
          {detailQuery.isError ? errText(detailQuery.error) : '事件不存在'}
        </div>
      ) : (
        <>
          <div className="rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2.5">
            <div className="text-sm font-semibold text-slate-100">{detailQuery.data.event.title}</div>
            <div className="mt-1 text-[11px] text-slate-500">
              {detailQuery.data.event.start} ~ {detailQuery.data.event.end}
              {detailQuery.data.event.scope ? ` · ${detailQuery.data.event.scope}` : ''} · 来源：
              {detailQuery.data.event.source === 'rule' ? '规则生成' : '手工录入'}
            </div>
            {detailQuery.data.event.note && (
              <div className="mt-1 text-xs text-slate-400">{detailQuery.data.event.note}</div>
            )}
          </div>

          <Button
            block
            size="small"
            color="primary"
            fill="outline"
            loading={analyzeMutation.isPending}
            onClick={() => analyzeMutation.mutate()}
          >
            <span className="inline-flex items-center gap-1.5">
              <Sparkles className="h-3.5 w-3.5" />
              {detailQuery.data.analysis ? '重新分析' : 'AI 影响分析'}
            </span>
          </Button>
          {analysisError && (
            <div className="rounded-xl border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-400">
              {analysisError}
            </div>
          )}

          <VerdictCard
            verdict={detailQuery.data.analysis?.verdict ?? null}
            provenance={detailQuery.data.analysis?.provenance ?? null}
          />

          <EarningsProbe />
        </>
      )}
    </div>
  )
}

// ===== verdict 渲染：direction 徽标 / logic_chain / 受益受损 / 五元组页脚 =====

function VerdictCard({
  verdict,
  provenance,
}: {
  verdict: EventVerdict | null
  provenance: EventProvenance | null
}) {
  if (!verdict) {
    return (
      <div className="px-1 text-xs text-slate-500">尚未生成 AI 影响分析——点击上方按钮触发。</div>
    )
  }
  const direction = verdict.direction ?? '—'
  const dirClass =
    direction === '利好'
      ? 'border-red-500/40 bg-red-500/10 text-red-400'
      : direction === '利空'
        ? 'border-emerald-500/40 bg-emerald-500/10 text-emerald-400'
        : 'border-slate-700 bg-slate-800 text-slate-400'
  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="flex flex-wrap items-center gap-2">
        <span className={`rounded-full border px-2 py-px text-[11px] font-medium ${dirClass}`}>
          {direction}
        </span>
        {typeof verdict.intensity === 'number' && (
          <span className="text-[11px] text-slate-400">力度 {verdict.intensity}/5</span>
        )}
        {verdict.confidence && (
          <span className="text-[11px] text-slate-500">置信度 {verdict.confidence}</span>
        )}
      </div>
      {verdict.logic_chain && (
        <div className="mt-2 whitespace-pre-wrap break-words text-xs leading-relaxed text-slate-100">
          {verdict.logic_chain}
        </div>
      )}
      {(verdict.beneficiary_sectors?.length ?? 0) > 0 && (
        <div className="mt-2 text-[11px] text-red-400">
          受益：{verdict.beneficiary_sectors?.join('、')}
        </div>
      )}
      {(verdict.adverse_sectors?.length ?? 0) > 0 && (
        <div className="mt-1 text-[11px] text-emerald-400">
          受损：{verdict.adverse_sectors?.join('、')}
        </div>
      )}
      {provenance && (
        <div className="mt-2.5 border-t border-slate-800 pt-2 text-[10px] leading-relaxed text-slate-500">
          数据覆盖率 {(100 * (provenance.data_coverage ?? 0)).toFixed(0)}% · 置信度{' '}
          {provenance.confidence ?? '—'} ·{' '}
          {cnDateTimeFromUtc(provenance.generated_at) || (provenance.generated_at?.slice(0, 19).replace('T', ' ') ?? '')} · 模型 {provenance.model ?? '—'}
          <br />
          {provenance.risk_notice}
        </div>
      )}
    </div>
  )
}

// ===== 预约披露探针（东财源；移动紧凑表格） =====

function EarningsProbe() {
  const [date, setDate] = useState('')
  const valid = /^\d{4}-\d{2}-\d{2}$/.test(date)
  const query = useQuery({
    queryKey: ['events', 'earnings', date],
    queryFn: () => eventsApi.earningsByDate(date),
    enabled: valid,
    staleTime: 5 * 60_000, // 东财上游慢，避免频繁回源
  })

  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/40 p-3">
      <div className="mb-2 text-xs font-medium text-slate-400">个股预约披露（东财源）</div>
      <input
        type="date"
        value={date}
        onChange={e => setDate(e.target.value)}
        className="w-40 rounded-lg border border-slate-700 bg-slate-900 px-2.5 py-1.5 text-xs text-slate-100"
      />
      {valid && query.isFetching && (
        <div className="mt-2 flex items-center gap-2 text-xs text-slate-500">
          <SpinLoading style={{ '--size': '14px' }} /> 查询中…
        </div>
      )}
      {query.isError && (
        <div className="mt-2 text-[11px] text-red-400">{errText(query.error)}</div>
      )}
      {query.data && (
        <div className="mt-2">
          {query.data.degraded ? (
            <div className="text-[11px] text-amber-400">{query.data.note}</div>
          ) : query.data.items.length === 0 ? (
            <div className="text-[11px] text-slate-500">该日无预约/实际披露记录。</div>
          ) : (
            <table className="w-full border-collapse text-[11px]">
              <thead>
                <tr className="border-b border-slate-800 text-slate-500">
                  <th className="py-1 text-left font-medium">代码</th>
                  <th className="py-1 text-left font-medium">名称 / 报告期</th>
                  <th className="py-1 text-left font-medium">预约日</th>
                  <th className="py-1 text-right font-medium">状态</th>
                </tr>
              </thead>
              <tbody>
                {query.data.items.slice(0, 20).map(row => (
                  <tr key={row.secucode ?? row.symbol} className="border-b border-slate-800/50">
                    <td className="py-1 font-mono text-slate-300">{row.symbol}</td>
                    <td className="py-1 text-slate-200">
                      {row.name}
                      <span className="block text-[10px] text-slate-500">{row.report_name ?? '—'}</span>
                    </td>
                    <td className="py-1 text-slate-400">{row.appoint_date ?? '—'}</td>
                    <td
                      className={`py-1 text-right ${row.is_published ? 'text-emerald-400' : 'text-amber-400'}`}
                    >
                      {row.is_published ? '已披露' : '预约'}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {!query.data.degraded && query.data.items.length > 20 && (
            <div className="mt-1 text-[10px] text-slate-500">
              仅显示前 20 条（共 {query.data.items.length} 条）。
            </div>
          )}
        </div>
      )}
    </div>
  )
}
