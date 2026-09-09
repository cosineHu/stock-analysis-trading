// AI 日报扩展页（票 M5-03）—— 列表 + 详情两态：
//   ① 报告列表：GET /api/ai/reports 分页（trade_date DESC），行含时段/标题/置信度/披露完整性；
//   ② 报告详情：披露五元组横幅（§10.7：覆盖率/置信度/生成时间/模型标识/风险提示，
//      缺一以「（缺失）」占位并显式警示——后端不静默补零，前端如实透传）+ 正文受控渲染。
//
// **content_html 受控渲染（sandbox）说明**：正文为后端 Thymeleaf 模板渲染结果（自家模板
// 输出，非不受信输入），但仍不直接 innerHTML 注入页面 DOM——经 <iframe sandbox=""> 渲染：
//   - sandbox 空值 = 禁脚本、禁同源、禁表单/弹窗（纵深防御：即使未来正文来源变化，
//     也不升级为 XSS 面）；
//   - 模板自带内联样式与暗色底，iframe 天然样式隔离，不污染 vendor 页面主题。
// 数据走本仓 /api/ai/reports（票 M5-03 ReportTspController，经 ./api.ts 解包 COLA 信封）。
// 错误边界由 ExtensionBoundary 天然隔离；fetch / COLA success=false 的 UI 态分区呈现。
import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ArrowLeft, FileText, RefreshCw } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { cn } from '@/lib/cn'
import { AiDailyApiError, aiDailyApi, aiDailyQK, type ReportProvenance } from './api'

const PAGE_SIZE = 20

/** 统一错误文案：COLA errCode 附注 + 兜底 */
function errText(err: unknown): string {
  if (err instanceof AiDailyApiError) {
    return err.code ? `${err.message}（${err.code}）` : err.message
  }
  return err instanceof Error ? err.message : String(err)
}

/** ISO 时刻 → 本地可读（YYYY-MM-DD HH:mm）；null 透传（不补零） */
function fmtIso(iso: string | null): string {
  if (iso == null) return '（缺失）'
  return iso.slice(0, 16).replace('T', ' ')
}

function SectionCard({ title, extra, children }: {
  title: React.ReactNode
  extra?: React.ReactNode
  children: React.ReactNode
}) {
  return (
    <section className="overflow-hidden rounded-xl border border-border bg-surface/40 shadow-sm">
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border/60 px-3 py-2">
        <h2 className="text-xs font-semibold text-foreground">{title}</h2>
        {extra}
      </div>
      {children}
    </section>
  )
}

function QueryErrorBox({ message, onRetry }: { message: string; onRetry: () => void }) {
  return (
    <div className="flex items-center justify-between gap-3 px-3 py-2.5">
      <div className="min-w-0 truncate text-xs text-danger">加载失败：{message}</div>
      <button
        type="button"
        onClick={onRetry}
        className="inline-flex h-7 shrink-0 items-center gap-1 rounded-btn border border-border px-2 text-[11px] text-secondary hover:bg-elevated cursor-pointer"
      >
        <RefreshCw className="h-3 w-3" />重试
      </button>
    </div>
  )
}

const CONFIDENCE_CLASS: Record<string, string> = {
  HIGH: 'border-bull/30 bg-bull/10 text-bull',
  MEDIUM: 'border-warning/30 bg-warning/10 text-warning',
  LOW: 'border-bear/30 bg-bear/10 text-bear',
}

function ConfidenceBadge({ confidence }: { confidence: string | null }) {
  if (confidence == null || confidence === '') {
    return <span className="text-[11px] text-muted">（缺失）</span>
  }
  return (
    <span
      className={cn(
        'inline-flex whitespace-nowrap rounded-full border px-1.5 py-px text-[10px] font-medium',
        CONFIDENCE_CLASS[confidence] ?? 'border-border bg-elevated text-secondary',
      )}
    >
      {confidence}
    </span>
  )
}

const th = 'border-b border-border/60 bg-surface/60 px-2.5 py-1.5 text-left text-[10px] font-medium uppercase tracking-wide text-muted'
const td = 'border-b border-border/40 px-2.5 py-1.5 align-middle'

/** 五元组横幅单元格（数值缺失不补零，如实占位） */
function ProvenanceCell({ label, value, valueClass }: { label: string; value: React.ReactNode; valueClass?: string }) {
  return (
    <div className="min-w-[120px] flex-1 px-2 py-1.5">
      <div className="text-[9px] text-muted">{label}</div>
      <div className={cn('mt-0.5 truncate text-[11px] font-semibold text-foreground', valueClass)} title={typeof value === 'string' ? value : undefined}>
        {value}
      </div>
    </div>
  )
}

function ProvenanceBanner({ provenance }: { provenance: ReportProvenance }) {
  const coverage = provenance.data_coverage != null
    ? `${Math.round(provenance.data_coverage * 100)}%`
    : '（缺失）'
  return (
    <div>
      {!provenance.complete && (
        <div className="mb-2 rounded-lg border border-warning/30 bg-warning/10 px-3 py-1.5 text-[11px] font-medium text-warning">
          ⚠ 披露不完整：五元组存在缺失项（以下「（缺失）」为如实占位，后端不静默补零）
        </div>
      )}
      <div className="flex flex-wrap items-stretch gap-px rounded-lg border border-border/60 bg-border">
        <ProvenanceCell
          label="数据覆盖率"
          value={coverage}
          valueClass={provenance.data_coverage != null ? '' : 'text-warning'}
        />
        <ProvenanceCell
          label="置信度"
          value={provenance.confidence ?? '（缺失）'}
          valueClass={provenance.confidence == null ? 'text-warning' : ''}
        />
        <ProvenanceCell
          label="生成时间"
          value={fmtIso(provenance.generated_at)}
          valueClass={provenance.generated_at == null ? 'text-warning' : 'font-mono'}
        />
        <ProvenanceCell
          label="模型标识"
          value={provenance.model ?? '（缺失）'}
          valueClass={provenance.model == null ? 'text-warning' : 'font-mono'}
        />
        <ProvenanceCell
          label="风险提示"
          value={provenance.risk_notice ?? '（缺失）'}
          valueClass={provenance.risk_notice == null ? 'text-warning' : ''}
        />
      </div>
    </div>
  )
}

export function AiDailyPage() {
  const [page, setPage] = useState(0)
  const [selectedId, setSelectedId] = useState<string | null>(null)

  const listQ = useQuery({
    queryKey: aiDailyQK.list(page, PAGE_SIZE),
    queryFn: () => aiDailyApi.list(page, PAGE_SIZE),
  })
  const detailQ = useQuery({
    queryKey: aiDailyQK.detail(selectedId),
    queryFn: () => aiDailyApi.detail(selectedId!),
    enabled: selectedId != null,
  })

  // ── 详情态：五元组横幅 + sandbox 受控渲染 ─────────────────
  if (selectedId != null) {
    const detail = detailQ.data
    return (
      <div>
        <PageHeader
          title="AI 日报"
          subtitle={detail != null ? `${detail.trade_date} · ${detail.period_label}` : '报告详情'}
          right={
            <button
              type="button"
              onClick={() => setSelectedId(null)}
              className="inline-flex h-8 items-center gap-1.5 rounded-btn border border-border px-2.5 text-xs text-secondary hover:bg-elevated hover:text-foreground transition-colors cursor-pointer"
            >
              <ArrowLeft className="h-3.5 w-3.5" />返回列表
            </button>
          }
        />
        <div className="px-5 py-4">
          <div className="mx-auto max-w-6xl space-y-4">
            {detailQ.isError ? (
              <SectionCard title="报告详情">
                <QueryErrorBox message={errText(detailQ.error)} onRetry={() => detailQ.refetch()} />
              </SectionCard>
            ) : detailQ.isLoading || detail == null ? (
              <div className="rounded-xl border border-dashed border-border px-6 py-12 text-center text-xs text-muted">加载中…</div>
            ) : (
              <>
                {/* 披露五元组横幅（§10.7 强制） */}
                <SectionCard title="披露信息（数据覆盖率 / 置信度 / 生成时间 / 模型标识 / 风险提示）">
                  <div className="p-2">
                    <ProvenanceBanner provenance={detail.provenance} />
                  </div>
                </SectionCard>
                {/* 正文：Thymeleaf 渲染结果，iframe sandbox 受控渲染（见文件头说明） */}
                <SectionCard title={detail.title ?? '报告正文'}>
                  <iframe
                    title="AI 日报正文（sandbox 受控渲染）"
                    sandbox=""
                    srcDoc={detail.content_html}
                    className="h-[75vh] w-full border-0 bg-[#12151c]"
                  />
                </SectionCard>
              </>
            )}
          </div>
        </div>
      </div>
    )
  }

  // ── 列表态 ────────────────────────────────────────────────
  const items = listQ.data?.items ?? []
  const total = listQ.data?.total ?? 0
  const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE))
  return (
    <div>
      <PageHeader
        title="AI 日报"
        subtitle="四专家编排每日报告 —— 盘前 / 午盘 / 盘后（披露五元组随报告落库）"
        right={
          <button
            type="button"
            onClick={() => listQ.refetch()}
            className="inline-flex h-8 items-center gap-1.5 rounded-btn border border-border px-2.5 text-xs text-secondary hover:bg-elevated hover:text-foreground transition-colors cursor-pointer"
          >
            <RefreshCw className="h-3.5 w-3.5" />刷新
          </button>
        }
      />
      <div className="px-5 py-4">
        <div className="mx-auto max-w-6xl space-y-4">
          {listQ.isLoading ? (
            <div className="rounded-xl border border-dashed border-border px-6 py-12 text-center text-xs text-muted">加载中…</div>
          ) : listQ.isError ? (
            <SectionCard title="报告列表">
              <QueryErrorBox message={errText(listQ.error)} onRetry={() => listQ.refetch()} />
            </SectionCard>
          ) : items.length === 0 ? (
            <div className="rounded-xl border border-dashed border-border">
              <EmptyState
                icon={FileText}
                title="暂无日报"
                hint="报告由调度编排链（票04）在交易日按时段生成落库；当前尚无任何 AI 日报。"
              />
            </div>
          ) : (
            <SectionCard
              title={`报告列表（${total}）`}
              extra={<span className="text-[10px] text-muted">按交易日倒序 · 点击行查看详情</span>}
            >
              <div className="overflow-x-auto">
                <table className="w-full min-w-[680px] text-xs">
                  <thead>
                    <tr>
                      <th className={th}>交易日</th>
                      <th className={th}>时段</th>
                      <th className={th}>标题</th>
                      <th className={th}>置信度</th>
                      <th className={th}>披露</th>
                      <th className={th}>模型标识</th>
                      <th className={th}>生成时间</th>
                    </tr>
                  </thead>
                  <tbody>
                    {items.map(r => (
                      <tr
                        key={r.id}
                        onClick={() => setSelectedId(r.id)}
                        className="cursor-pointer transition-colors hover:bg-elevated/60"
                      >
                        <td className={cn(td, 'whitespace-nowrap font-mono text-[11px] text-secondary')}>{r.trade_date}</td>
                        <td className={td}>
                          <span className="inline-flex whitespace-nowrap rounded-full border border-accent/30 bg-accent/10 px-1.5 py-px text-[10px] font-medium text-accent">
                            {r.period_label}
                          </span>
                        </td>
                        <td className={cn(td, 'max-w-[240px] truncate font-medium text-foreground')}>{r.title ?? '—'}</td>
                        <td className={td}><ConfidenceBadge confidence={r.provenance?.confidence ?? null} /></td>
                        <td className={td}>
                          {r.provenance?.complete ? (
                            <span className="text-[10px] text-bull">完整</span>
                          ) : (
                            <span className="text-[10px] font-medium text-warning">披露不完整</span>
                          )}
                        </td>
                        <td className={cn(td, 'max-w-[180px] truncate font-mono text-[10px] text-muted')} title={r.provenance?.model ?? undefined}>
                          {r.provenance?.model ?? '（缺失）'}
                        </td>
                        <td className={cn(td, 'whitespace-nowrap font-mono text-[11px] text-muted')}>
                          {fmtIso(r.provenance?.generated_at ?? null)}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              {/* 分页（trade_date DESC；后端 fail-closed 护栏 page≥0 / 1..100） */}
              <div className="flex items-center justify-between border-t border-border/60 px-3 py-2">
                <span className="text-[10px] text-muted">第 {page + 1} / {totalPages} 页 · 共 {total} 份</span>
                <span className="flex gap-1.5">
                  <button
                    type="button"
                    disabled={page === 0}
                    onClick={() => setPage(p => Math.max(0, p - 1))}
                    className="inline-flex h-7 items-center rounded-btn border border-border px-2 text-[11px] text-secondary hover:bg-elevated disabled:cursor-not-allowed disabled:opacity-50 cursor-pointer"
                  >
                    上一页
                  </button>
                  <button
                    type="button"
                    disabled={page + 1 >= totalPages}
                    onClick={() => setPage(p => p + 1)}
                    className="inline-flex h-7 items-center rounded-btn border border-border px-2 text-[11px] text-secondary hover:bg-elevated disabled:cursor-not-allowed disabled:opacity-50 cursor-pointer"
                  >
                    下一页
                  </button>
                </span>
              </div>
            </SectionCard>
          )}
        </div>
      </div>
    </div>
  )
}
