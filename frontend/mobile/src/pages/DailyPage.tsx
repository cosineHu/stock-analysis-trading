// AI 日报页（票 04）—— /m/daily（tab4）。桌面先例：external/.../ai-daily/AiDailyPage.tsx（逐功能对照）：
//   ① 报告列表：GET /api/ai/reports 分页（trade_date DESC），行含时段徽标/日期/标题/披露完整性；
//   ② 阅读视图：披露五元组页脚（§10.7：覆盖率/置信度/生成时间/模型标识/风险提示，
//      缺一「（缺失）」如实占位 + complete=false 横幅警示——后端不静默补零，前端如实透传）+ 正文渲染。
//
// **content_html 渲染决定（票面二选一）：dangerouslySetInnerHTML 直注。**
// 理由：正文为后端 Thymeleaf 模板渲染产物（自家模板输出，非不受信输入；票面明示可信）；
// 桌面端走 <iframe sandbox="">（样式隔离 + 纵深防御），移动端不用 iframe 因其固定高度与
// 移动端原生平滚/字体缩放冲突，且无 DOMPurify 依赖可引（依赖归主线，见票 04 汇报）；
// 风险兜底：沙箱 SW 壳缓存不落 /api（vite.config navigateFallbackDenylist），正文仅文本/表格类标记。
//
// 布局：单列；?page=（从 1 起）&report=（报告 id）控制列表/阅读态，支持历史与直开。
import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useLocation, useNavigate } from 'react-router-dom'
import { parseDailyLocation, updateDailyLocation } from '../lib/dailyNavigation'
import { Toast } from 'antd-mobile'
import { Archive, ArrowLeft, FileText, LineChart, RefreshCw } from 'lucide-react'
import SaveSnapshotDialog from '../components/SaveSnapshotDialog'
import type { SnapshotPrefill } from '../components/SaveSnapshotDialog'
import { aiApi, aiQK, type ReportItem, type ReportProvenance } from '../api/ai'
import { recapApi, type RecapReport } from '../api/recap'
import { AiAnalyzeCard } from '../components/AiAnalyzeCard'
import Markdown from '../components/Markdown'
import { cnDateTimeFromUtc } from '../lib/format'

const PAGE_SIZE = 20

/** 统一错误文案：COLA errCode 附注 + 兜底（桌面 errText 同构，errCode 来自 client.ApiError） */
function errText(err: unknown): string {
  if (err instanceof Error) {
    const code = (err as { code?: string }).code
    return code ? `${err.message}（${code}）` : err.message
  }
  return String(err)
}

/** ISO 时刻 → 北京可读（YYYY-MM-DD HH:mm）；null 透传「（缺失）」（不补零）。
 *  此前 slice 直显 UTC 原值——与桌面端同款双标（补记·三十九），统一走
 *  cnDateTimeFromUtc，非法串回落旧截断。 */
function fmtIso(iso: string | null): string {
  if (iso == null) return '（缺失）'
  return (cnDateTimeFromUtc(iso) || iso.slice(0, 16).replace('T', ' ')).slice(0, 16)
}

/** 时段徽标配色：morning=盘前 sky / midday=午盘 amber / close=盘后 emerald（未知回落 slate） */
const PERIOD_BADGE: Record<string, string> = {
  morning: 'border-sky-500/40 bg-sky-500/10 text-sky-300',
  midday: 'border-amber-500/40 bg-amber-500/10 text-amber-300',
  close: 'border-emerald-500/40 bg-emerald-500/10 text-emerald-300',
}

function PeriodBadge({ period, label }: { period: string; label: string }) {
  return (
    <span
      className={`inline-flex shrink-0 whitespace-nowrap rounded-full border px-1.5 py-px text-[10px] font-medium ${
        PERIOD_BADGE[period] ?? 'border-slate-700 bg-slate-800 text-slate-300'
      }`}
    >
      {label || period}
    </span>
  )
}

/** 置信度徽标（HIGH/MEDIUM/LOW 色分，缺失灰占位） */
const CONFIDENCE_CLASS: Record<string, string> = {
  HIGH: 'border-emerald-500/40 bg-emerald-500/10 text-emerald-300',
  MEDIUM: 'border-amber-500/40 bg-amber-500/10 text-amber-300',
  LOW: 'border-rose-500/40 bg-rose-500/10 text-rose-300',
}

function ConfidenceBadge({ confidence }: { confidence: string | null }) {
  if (confidence == null || confidence === '') {
    return <span className="text-[11px] text-slate-500">（缺失）</span>
  }
  return (
    <span
      className={`inline-flex whitespace-nowrap rounded-full border px-1.5 py-px text-[10px] font-medium ${
        CONFIDENCE_CLASS[confidence] ?? 'border-slate-700 bg-slate-800 text-slate-300'
      }`}
    >
      {confidence}
    </span>
  )
}

/** 五元组行（数值缺失不补零，如实占位——桌面 ProvenanceCell 同语义，移动纵向排布） */
function ProvenanceFooter({ provenance }: { provenance: ReportProvenance }) {
  const coverage = provenance.data_coverage != null
    ? `${Math.round(provenance.data_coverage * 100)}%`
    : '（缺失）'
  const rows: Array<[string, string, boolean]> = [
    // [标签, 值, 是否缺失]
    ['数据覆盖率', coverage, provenance.data_coverage == null],
    ['置信度', provenance.confidence ?? '（缺失）', provenance.confidence == null],
    ['生成时间', fmtIso(provenance.generated_at), provenance.generated_at == null],
    ['模型标识', provenance.model ?? '（缺失）', provenance.model == null],
    ['风险提示', provenance.risk_notice ?? '（缺失）', provenance.risk_notice == null],
  ]
  return (
    <div className="mt-4 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="text-[10px] font-semibold uppercase tracking-wide text-slate-500">
        披露信息（数据覆盖率 / 置信度 / 生成时间 / 模型标识 / 风险提示）
      </div>
      {rows.map(([label, value, missing]) => (
        <div key={label} className="mt-2 flex gap-2 text-[11px] leading-relaxed">
          <span className="w-16 shrink-0 text-slate-500">{label}</span>
          <span className={`min-w-0 flex-1 break-words ${missing ? 'font-medium text-amber-400' : 'text-slate-300'}`}>
            {value}
          </span>
        </div>
      ))}
      <div className="mt-2 border-t border-slate-800 pt-2 text-[10px] text-slate-600">
        本报告由 AI 自动生成，仅供研究参考，不构成投资建议。
      </div>
    </div>
  )
}

/** 报告卡用同级原生链接分别打开报告与市场环境，避免嵌套交互控件。 */
function ReportRow({ report, reportTo, listKey, onOpen }: {
  report: ReportItem
  reportTo: string
  listKey: string
  onOpen: () => void
}) {
  return (
    <article className="w-full rounded-xl border border-slate-800 bg-slate-900/60 p-3 transition-colors">
      <div className="flex flex-wrap items-center gap-2">
        <PeriodBadge period={report.period} label={report.period_label} />
        <span className="font-mono text-[11px] text-slate-400">{report.trade_date}</span>
        <span className="ml-auto flex items-center gap-2 text-[10px]">
          <Link
            to={`/regime?date=${encodeURIComponent(report.trade_date)}`}
            aria-label={`${report.trade_date} 市场环境`}
            className="inline-flex min-h-11 min-w-11 items-center justify-center gap-1 rounded-lg bg-slate-800 px-2 text-slate-300 transition-colors hover:bg-slate-700 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400 active:bg-slate-700"
          >
            <LineChart className="h-4 w-4" /> 环境
          </Link>
          <ConfidenceBadge confidence={report.provenance?.confidence ?? null} />
          {report.provenance?.complete ? (
            <span className="text-emerald-400">披露完整</span>
          ) : (
            <span className="font-medium text-amber-400">披露不完整</span>
          )}
        </span>
      </div>
      <Link
        to={reportTo}
        state={{ dailyListKey: listKey }}
        onClick={event => {
          if (!event.defaultPrevented && event.button === 0 && !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey) onOpen()
        }}
        data-report-id={report.id}
        aria-label={`阅读 ${report.trade_date} ${report.period_label || report.period} 报告：${report.title ?? '无标题'}`}
        className="mt-1.5 block min-h-11 rounded-sm py-1 text-sm font-medium text-slate-100 transition-colors hover:text-sky-200 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400"
      >
        {report.title ?? '（无标题）'}
      </Link>
      <div className="mt-1 flex items-center gap-2 text-[10px] text-slate-500">
        <span className="truncate font-mono">{report.provenance?.model ?? '（缺失）'}</span>
        <span className="ml-auto shrink-0">生成 {fmtIso(report.provenance?.generated_at ?? null)}</span>
      </div>
    </article>
  )
}

// ===== 页面 =====

export default function DailyPage() {
  const location = useLocation()
  const navigate = useNavigate()
  const { page, reportId: selectedId } = parseDailyLocation(location.search)
  const rootRef = useRef<HTMLDivElement>(null)
  const listPosition = useRef<{ key: string; page: number; y: number; reportId: string } | null>(null)
  const previousReport = useRef(selectedId)
  const restoreList = useRef(false)
  const [snapshot, setSnapshot] = useState<SnapshotPrefill | null>(null)

  const listQ = useQuery({
    queryKey: aiQK.reports(page, PAGE_SIZE),
    queryFn: () => aiApi.reports(page, PAGE_SIZE),
  })
  const detailQ = useQuery({
    queryKey: aiQK.report(selectedId),
    queryFn: () => aiApi.report(selectedId!),
    enabled: selectedId != null,
  })

  useEffect(() => {
    if (previousReport.current !== selectedId) {
      setSnapshot(null)
      restoreList.current = selectedId == null
      if (selectedId != null) {
        rootRef.current?.querySelector<HTMLButtonElement>('button')?.focus({ preventScroll: true })
        window.scrollTo({ top: 0, behavior: 'instant' })
      }
      previousReport.current = selectedId
    }
    // Wait for the list DOM before restoring; never persist content or change global scroll policy.
    const saved = listPosition.current
    if (restoreList.current && selectedId == null && !listQ.isPending) {
      restoreList.current = false
      if (saved?.page === page) {
        const link = Array.from(rootRef.current?.querySelectorAll<HTMLAnchorElement>('a[data-report-id]') ?? [])
          .find(element => element.dataset.reportId === saved.reportId)
        link?.focus({ preventScroll: true })
        window.scrollTo({ top: saved.y, behavior: 'instant' })
      }
    }
  }, [selectedId, page, listQ.isPending])

  const returnToList = () => {
    // Only go back when this mounted page can prove that it opened the previous list entry.
    // A refreshed/direct URL has no such proof and replaces itself with its URL-derived list.
    if (listPosition.current != null && listPosition.current.key === location.state?.dailyListKey) navigate(-1)
    else navigate({ pathname: location.pathname, search: updateDailyLocation(location.search, { page, reportId: null }) }, { replace: true })
  }

  // ── 阅读视图：返回 + 元信息 + 五元组页脚 + 正文直注 ──────────
  if (selectedId != null) {
    const detail = detailQ.data
    return (
      <div ref={rootRef} className="space-y-3">
      <div className="flex items-center gap-2">
        <button
          type="button"
          onClick={returnToList}
          className="inline-flex min-h-11 items-center gap-1.5 rounded-lg border border-slate-700 px-3 text-xs text-slate-300 transition-colors hover:bg-slate-800 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400 active:bg-slate-800"
        >
          <ArrowLeft className="h-3.5 w-3.5" />返回列表
        </button>
        {/* P4 时间锚（M13）：读这份结论时一跳回它当天的市场环境（环境页定位高亮） */}
        {detailQ.data?.trade_date && (
          <Link
            to={`/regime?date=${encodeURIComponent(detailQ.data.trade_date)}`}
            aria-label={`${detailQ.data.trade_date} 市场环境`}
            className="inline-flex min-h-11 items-center gap-1 rounded-lg border border-slate-700 px-2.5 text-xs text-slate-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400 active:bg-slate-800"
          >
            <LineChart className="h-3.5 w-3.5" />{detailQ.data.trade_date} 环境
          </Link>
        )}
      </div>

        {/* 存为研究快照（M12-P2.5：日报 → 快照一键固化；结论预填 = 正文剥 HTML 纯文本前 1500 字） */}
        {detailQ.data != null && (
          <button
            type="button"
            onClick={() => {
              const d = detailQ.data!
              const plain = new DOMParser()
                .parseFromString(d.content_html, 'text/html')
                .body.textContent?.replace(/\s+/g, ' ')
                .trim() ?? ''
              setSnapshot({
                source: 'daily',
                subject: `日报 ${d.trade_date}`,
                title: d.title ?? '',
                conclusion: plain.slice(0, 1500),
                // 证据自动采集：披露五元组 → 证据条 + 缺项 → missing（VT missing evidence visible）
                evidence: (() => {
                  const p = d.provenance
                  if (!p) return []
                  const cov = p.data_coverage != null ? `${(p.data_coverage * 100).toFixed(0)}%` : '缺失'
                  return [{
                    kind: 'provenance',
                    ref: `覆盖率${cov} · 置信${p.confidence ?? '缺失'} · ${p.model ?? '模型缺失'}`.slice(0, 80),
                  }]
                })(),
                missing: (() => {
                  const p = d.provenance
                  if (!p) return ['披露五元组整体缺失']
                  const miss: string[] = []
                  if (p.data_coverage == null) miss.push('数据覆盖率缺失')
                  if (p.confidence == null) miss.push('置信度缺失')
                  if (p.generated_at == null) miss.push('生成时间缺失')
                  if (p.model == null) miss.push('模型标识缺失')
                  if (p.risk_notice == null) miss.push('风险提示缺失')
                  return miss.slice(0, 10)
                })(),
              })
            }}
            className="inline-flex min-h-11 items-center gap-1 rounded-md border border-slate-700 px-3 py-2 text-[11px] text-slate-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400 active:bg-slate-800"
          >
            <Archive className="h-3 w-3" /> 存为研究快照
          </button>
        )}

        {detailQ.isError ? (
          <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
            加载失败：{errText(detailQ.error)}
            <button
              type="button"
              onClick={() => void detailQ.refetch()}
              aria-label="重新加载报告"
              className="ml-2 inline-flex min-h-11 items-center gap-1 rounded-md border border-slate-700 px-3 text-[11px] text-slate-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400"
            >
              <RefreshCw className="h-3 w-3" />重试
            </button>
          </div>
        ) : detailQ.isLoading || detail == null ? (
          <div className="rounded-xl border border-dashed border-slate-800 px-6 py-12 text-center text-xs text-slate-500">
            加载中…
          </div>
        ) : (
          <>
            <div>
              <div className="flex items-center gap-2">
                <PeriodBadge period={detail.period} label={detail.period_label} />
                <span className="font-mono text-xs text-slate-400">{detail.trade_date}</span>
              </div>
              <h2 className="mt-1.5 text-base font-semibold leading-snug text-slate-100">
                {detail.title ?? '（无标题）'}
              </h2>
            </div>

            {!detail.provenance?.complete && (
              <div className="rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-[11px] font-medium text-amber-300">
                披露不完整：五元组存在缺失项（页脚「（缺失）」为如实占位，后端不静默补零）
              </div>
            )}

            {/* 正文：后端 Thymeleaf 渲染产物直注（决定与理由见文件头） */}
            <article
              className="break-words text-sm leading-relaxed text-slate-200 [&_table]:w-full [&_td]:border-b [&_td]:border-slate-800 [&_td]:px-1 [&_td]:py-1 [&_th]:border-b [&_th]:border-slate-800 [&_th]:px-1 [&_th]:py-1 [&_th]:text-left"
              dangerouslySetInnerHTML={{ __html: detail.content_html }}
            />

            <SaveSnapshotDialog prefill={snapshot} onClose={() => setSnapshot(null)} />

            {/* 披露五元组页脚（§10.7 强制） */}
            <ProvenanceFooter provenance={detail.provenance} />
          </>
        )}
      </div>
    )
  }

  // ── 列表态 ────────────────────────────────────────────────
  const items = listQ.data?.items ?? []
  const total = listQ.data?.total ?? 0
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE))
  return (
    <div ref={rootRef} className="space-y-3">
      <div className="flex items-center justify-between">
        <p className="text-[11px] text-slate-500">四专家编排每日报告 · 盘前/午盘/盘后 · 按交易日倒序</p>
        <button
          type="button"
          onClick={() => void listQ.refetch()}
          aria-label="刷新日报列表"
          className="inline-flex min-h-11 shrink-0 items-center gap-1 rounded-lg border border-slate-700 px-3 text-[11px] text-slate-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400 active:bg-slate-800"
        >
          <RefreshCw className="h-3 w-3" />刷新
        </button>
      </div>

      {/* M74 盘前简报（投资科学盘前日报吸收件）：隔夜外盘（腾讯美股指数）+
          昨日 A 股 + 今日事件窗口 → AI 流式简报。AiAnalyzeCard 共享卡（M62），
          meta.summary = 外盘速览行；未配 AI / 外盘不可得 = fail-closed 文案原样 */}
      <section className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
        <h2 className="mb-2 text-[13px] font-medium text-slate-300">
          盘前简报 · 隔夜外盘 + 昨日复盘 + 今日窗口
        </h2>
        <AiAnalyzeCard
          path="/api/market-recap/premarket"
          body={{}}
          focusPlaceholder="可选：今日关注点（如 隔夜重挫后的情绪传导）"
          footer={state => (
            <BriefReportHistory
              kind="premarket"
              saveContent={state.streaming || state.err || !state.content ? null : state.content}
              saveAsOf={state.meta?.as_of ?? null}
              saveSummary={state.meta?.summary ?? null}
            />
          )}
        />
      </section>

      {/* M76 午盘简报（M74 同族第六条流）：盘中指数（分钟会话现算）+ 板块
          资金流两侧 + 今日窗口 → AI 流式简报；非交易时段 = fail-closed 文案 */}
      <section className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
        <h2 className="mb-2 text-[13px] font-medium text-slate-300">
          午盘简报 · 盘中指数 + 板块资金流 + 今日窗口
        </h2>
        <AiAnalyzeCard
          path="/api/market-recap/midday"
          body={{}}
          focusPlaceholder="可选：下午关注点（如 资金回流方向）"
          footer={state => (
            <BriefReportHistory
              kind="midday"
              saveContent={state.streaming || state.err || !state.content ? null : state.content}
              saveAsOf={state.meta?.as_of ?? null}
              saveSummary={state.meta?.summary ?? null}
            />
          )}
        />
      </section>

      {listQ.isLoading ? (
        <div className="rounded-xl border border-dashed border-slate-800 px-6 py-12 text-center text-xs text-slate-500">
          加载中…
        </div>
      ) : listQ.isError ? (
        <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
          加载失败：{errText(listQ.error)}
          <button
            type="button"
            onClick={() => void listQ.refetch()}
            aria-label="重新加载报告"
              className="ml-2 inline-flex min-h-11 items-center gap-1 rounded-md border border-slate-700 px-3 text-[11px] text-slate-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400"
          >
            <RefreshCw className="h-3 w-3" />重试
          </button>
        </div>
      ) : items.length === 0 ? (
        <div className="rounded-xl border border-dashed border-slate-800 px-6 py-12 text-center">
          <FileText className="mx-auto h-6 w-6 text-slate-600" />
          <p className="mt-2 text-xs text-slate-500">暂无日报</p>
          <p className="mt-1 text-[10px] text-slate-600">报告由调度编排链在交易日按时段生成落库</p>
        </div>
      ) : (
        <>
          {items.map(r => (
            <ReportRow
              key={r.id}
              report={r}
              reportTo={updateDailyLocation(location.search, { page, reportId: r.id })}
              listKey={location.key}
              onOpen={() => {
                listPosition.current = { key: location.key, page, y: window.scrollY, reportId: r.id }
              }}
            />
          ))}
          {/* 分页（后端护栏 page≥0 / 1..100） */}
          <div className="flex items-center justify-between pt-1">
            <span className="text-[10px] text-slate-500">第 {page + 1} / {totalPages} 页 · 共 {total} 份</span>
            <span className="flex gap-1.5">
              <button
                type="button"
                disabled={page === 0}
                onClick={() => navigate({ search: updateDailyLocation(location.search, { page: Math.max(0, page - 1), reportId: null }) })}
                className="inline-flex min-h-11 items-center rounded-lg border border-slate-700 px-3 text-[11px] text-slate-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400 active:bg-slate-800 disabled:cursor-not-allowed disabled:opacity-40"
              >
                上一页
              </button>
              <button
                type="button"
                disabled={page + 1 >= totalPages}
                onClick={() => navigate({ search: updateDailyLocation(location.search, { page: page + 1, reportId: null }) })}
                className="inline-flex min-h-11 items-center rounded-lg border border-slate-700 px-3 text-[11px] text-slate-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-sky-400 active:bg-slate-800 disabled:cursor-not-allowed disabled:opacity-40"
              >
                下一页
              </button>
            </span>
          </div>
        </>
      )}
    </div>
  )
}

/** M78 简报历史行（MARKET_RECAP 档 kind 过滤面）：as_of + 来源徽章 + 时间，
 *  tap 展开 Markdown 全文 + 删除（后端 404 静默 Toast）。 */
function BriefReportRow({ report, onDeleted }: { report: RecapReport; onDeleted: () => void }) {
  const [open, setOpen] = useState(false)
  const [deleting, setDeleting] = useState(false)
  const badge = report.kind === 'premarket' ? '盘前' : report.kind === 'midday' ? '午盘' : report.kind
  return (
    <div className="rounded-lg border border-slate-800 bg-slate-900/60">
      <button
        type="button"
        onClick={() => setOpen(v => !v)}
        className="flex w-full items-center justify-between px-2.5 py-1.5 text-left"
      >
        <span className="flex min-w-0 flex-1 items-center gap-1.5">
          <span className="shrink-0 rounded bg-sky-500/15 px-1.5 py-0.5 text-[9px] text-sky-300">
            {badge ?? '简报'}
          </span>
          <span className="min-w-0 truncate text-[11px] text-slate-400">{report.as_of ?? '—'}</span>
        </span>
        <span className="ml-2 shrink-0 text-[10px] text-slate-600">
          {report.created_at?.slice(0, 16).replace('T', ' ') ?? ''}
        </span>
      </button>
      {open && (
        <div className="border-t border-slate-800/60 px-2.5 py-2">
          {report.summary != null && report.summary !== '' && (
            <p className="mb-1.5 text-[10px] leading-tight text-slate-500">{report.summary}</p>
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
                await recapApi.deleteReport(report.id)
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

/** M78 盘前/午盘简报历史（AiAnalyzeCard footer 消费——M64 流状态 + M73 历史折叠同构；
 *  kind 过滤本卡来源，存档走 /api/market-recap/reports（MARKET_RECAP 档共用，容量后端裁剪）。 */
function BriefReportHistory({ kind, saveContent, saveAsOf, saveSummary }: {
  kind: 'premarket' | 'midday'
  /** 生成完成的正文（null = 无可存状态，不渲染保存按钮） */
  saveContent: string | null
  saveAsOf: string | null
  saveSummary: string | null
}) {
  const queryClient = useQueryClient()
  const reportsQ = useQuery({
    queryKey: ['market-recap-reports'],
    queryFn: recapApi.reports,
    staleTime: 60_000,
  })
  const [saving, setSaving] = useState(false)
  const [historyOpen, setHistoryOpen] = useState(false)
  const mine = (reportsQ.data?.reports ?? []).filter(r => r.kind === kind)

  const save = async () => {
    if (saveContent == null) return
    setSaving(true)
    try {
      await recapApi.saveReport({
        as_of: saveAsOf ?? undefined,
        content: saveContent,
        kind,
        summary: saveSummary ?? undefined,
      })
      setHistoryOpen(true)
      Toast.show({ content: '已存为简报' })
      void queryClient.invalidateQueries({ queryKey: ['market-recap-reports'] })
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
          {saving ? '保存中…' : '存为简报'}
        </button>
      )}
      <button
        type="button"
        onClick={() => setHistoryOpen(v => !v)}
        className="w-full text-center text-[11px] text-slate-500 active:text-slate-300"
      >
        {historyOpen ? '收起简报历史' : `简报历史${mine.length > 0 ? `（${mine.length}）` : ''}`}
      </button>
      {historyOpen && (
        <div className="mt-1.5 space-y-1.5">
          {mine.length === 0 && (
            <p className="rounded-lg bg-slate-800/40 px-3 py-2 text-[11px] text-slate-500">
              还没有简报存档——生成后点「存为简报」
            </p>
          )}
          {mine.map(r => (
            <BriefReportRow
              key={r.id}
              report={r}
              onDeleted={() => void queryClient.invalidateQueries({ queryKey: ['market-recap-reports'] })}
            />
          ))}
        </div>
      )}
    </div>
  )
}
