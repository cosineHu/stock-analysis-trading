// 上游同步页（票 M7-02）—— 6 上游 checkpoint 可视化（M0 scripts/upstream-sync 周报
// 的实时工作台面，只读：web 端不做 fetch/同步动作）：
//   上游卡片网格（tier 徽标 sidecar/framework + 状态徽标 synced=绿/behind=橙/unknown=灰 +
//   pinned→head 短 hash + version→latest_tag + integration/cadence/advice + behind_count）
//   + Tier C port-trace 表格（静态面：条目 + status/milestone，live diff 指引跑
//   scripts/upstream-sync --fetch）。
// 数据走 ./api.ts（冻结契约 GET /api/upstream/checkpoints，服务端缓存约 10 分钟）；
// 顶栏「刷新」POST /refresh 强制失效后 invalidate 重取。degraded=true 页顶黄条显示
// note；degraded 且 sources 空 → 页内空态（docs/upstream 缺失或离线，Q3 整面优雅
// 降级不报错）。加载/错误态沿 ai-research 处理方式；错误边界由 ExtensionBoundary
// 天然隔离。
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { GitCompareArrows, Loader2, RefreshCw, TriangleAlert, Unplug } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { cn } from '@/lib/cn'
import { cnDateTimeFromUtc } from '@/lib/format'
import { UpstreamApiError, upstreamApi, upstreamSyncQK } from './api'
import type { PortTrace, UpstreamSource, UpstreamSyncState } from './api'

/** 统一错误文案：COLA errCode 附注 + 兜底（ai-research 同款） */
function errText(err: unknown): string {
  if (err instanceof UpstreamApiError) {
    return err.code ? `${err.message}（${err.code}）` : err.message
  }
  return err instanceof Error ? err.message : String(err)
}

/** ISO 时刻 → 北京可读（YYYY-MM-DD HH:mm）；非法回落旧截断（同 ai-daily 时区修正） */
function fmtIso(iso: string): string {
  return (cnDateTimeFromUtc(iso) || iso.slice(0, 16).replace('T', ' ')).slice(0, 16)
}

/** commit → 前 12 位短 hash；null（head 取不到）→ 「—」 */
function shortHash(commit: string | null): string {
  return commit ? commit.slice(0, 12) : '—'
}

// ===== 徽标元数据（色 token 沿 ai-research 语义 token：bull/warning/muted） =====

const STATE_META: Record<UpstreamSyncState, { label: string; cls: string }> = {
  synced: { label: '已同步', cls: 'border-bull/30 bg-bull/10 text-bull' },
  behind: { label: '落后', cls: 'border-warning/30 bg-warning/10 text-warning' },
  unknown: { label: '未知', cls: 'border-border bg-elevated text-muted' },
}

// ===== 上游卡片 =====

function SourceCard({ source }: { source: UpstreamSource }) {
  const state = STATE_META[source.state]
  const tagNewer = source.latest_tag != null && source.latest_tag !== source.version
  return (
    <div className="flex flex-col gap-2 rounded-card border border-border bg-surface/60 px-3.5 py-3">
      {/* 名称 + tier 徽标 + 状态徽标 + behind_count 醒目小标 */}
      <div className="flex flex-wrap items-center gap-1.5">
        <span className="text-sm font-medium text-foreground">{source.name}</span>
        <span
          className={cn(
            'rounded-full border px-1.5 py-px text-[10px]',
            source.tier === 'framework'
              ? 'border-accent/30 bg-accent/10 text-accent'
              : 'border-border bg-elevated text-secondary',
          )}
        >
          {source.tier}
        </span>
        <span className={cn('rounded-full border px-1.5 py-px text-[10px] font-medium', state.cls)}>
          {state.label}
        </span>
        {source.behind_count != null && source.behind_count > 0 && (
          <span className="rounded-full border border-warning/40 bg-warning/15 px-1.5 py-px text-[10px] font-semibold text-warning">
            落后 {source.behind_count} commits
          </span>
        )}
      </div>

      {/* repo（全 url，小字） */}
      <div className="truncate font-mono text-[10px] text-muted" title={source.repo}>
        {source.repo}
      </div>

      {/* pinned → upstream_head 短 hash（head 为 null 显示「—」） */}
      <div className="font-mono text-[11px]">
        <span className="text-secondary">{shortHash(source.pinned)}</span>
        <span className="mx-1 text-muted">→</span>
        <span className={source.upstream_head != null ? 'text-foreground' : 'text-muted'}>
          {shortHash(source.upstream_head)}
        </span>
      </div>

      {/* version + latest_tag（如 agentscope：2.0.2 → 最新 2.0.3） */}
      {(source.version != null || source.latest_tag != null) && (
        <div className="text-[11px]">
          <span className="font-mono text-secondary">{source.version ?? '—'}</span>
          {tagNewer && (
            <span className="text-muted">
              {' '}→ 最新 <span className="font-mono font-medium text-warning">{source.latest_tag}</span>
            </span>
          )}
        </div>
      )}

      {/* integration 标签（小圆角标签数组） */}
      {source.integration.length > 0 && (
        <div className="flex flex-wrap gap-1">
          {source.integration.map(tag => (
            <span
              key={tag}
              className="rounded-full border border-border bg-elevated px-1.5 py-px font-mono text-[10px] text-secondary"
            >
              {tag}
            </span>
          ))}
        </div>
      )}

      {/* cadence + advice（muted 小字） */}
      {(source.cadence != null || source.advice != null) && (
        <div className="mt-auto space-y-0.5 pt-0.5 text-[10px] text-muted">
          {source.cadence != null && <div>同步节奏：{source.cadence}</div>}
          {source.advice != null && <div className="leading-relaxed">{source.advice}</div>}
        </div>
      )}
    </div>
  )
}

// ===== Tier C port-trace 表格（静态面） =====

function PortTraceTable({ traces }: { traces: PortTrace[] }) {
  return (
    <section className="space-y-2">
      <h2 className="text-xs font-semibold text-secondary">
        移植追溯（Tier C port-trace 静态面 · live 分级跑 scripts/upstream-sync --fetch）
      </h2>
      <div className="overflow-x-auto rounded-card border border-border bg-surface/60">
        <table className="w-full text-left text-[11px]">
          <thead>
            <tr className="border-b border-border text-[10px] text-muted">
              <th className="px-3 py-2 font-medium">Java 类</th>
              <th className="px-3 py-2 font-medium">上游仓</th>
              <th className="px-3 py-2 font-medium">基线</th>
              <th className="px-3 py-2 font-medium">状态</th>
              <th className="px-3 py-2 font-medium">里程碑</th>
            </tr>
          </thead>
          <tbody>
            {traces.map((t, i) => (
              <tr key={`${t.java_class}-${t.milestone}-${i}`} className="border-b border-border/40 last:border-b-0">
                <td className="max-w-[260px] truncate px-3 py-2 font-mono text-foreground" title={t.java_class}>
                  {t.java_class}
                </td>
                <td className="whitespace-nowrap px-3 py-2 text-secondary">{t.repo}</td>
                <td className="whitespace-nowrap px-3 py-2 font-mono text-secondary">{shortHash(t.baseline)}</td>
                <td className="whitespace-nowrap px-3 py-2 font-mono text-secondary">{t.status}</td>
                <td className="whitespace-nowrap px-3 py-2 font-mono text-secondary">{t.milestone}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  )
}

// ===== 页面 =====

export function UpstreamSyncPage() {
  const queryClient = useQueryClient()

  const faceQ = useQuery({
    queryKey: upstreamSyncQK.checkpoints,
    queryFn: () => upstreamApi.checkpoints(),
  })

  // 「刷新」= POST /refresh 强制失效服务端缓存，成功后 invalidate 重取（ai-research 同款 invalidate）
  const refreshMut = useMutation({
    mutationFn: () => upstreamApi.refresh(),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: upstreamSyncQK.root })
    },
  })

  const face = faceQ.data
  const sources = face?.sources ?? []
  const traces = face?.traces ?? []
  // degraded 且 sources 空 = docs/upstream 缺失或离线的整面空态（Q3/Q6）
  const degradedEmpty = (face?.degraded ?? false) && sources.length === 0

  return (
    <div className="flex h-full flex-col">
      <PageHeader
        title="上游同步"
        subtitle="6 上游 lock + git 漂移 checkpoint（只读面，不做 fetch/同步动作）"
        titleExtra={face != null && (
          <span className="whitespace-nowrap text-[10px] text-muted">生成于 {fmtIso(face.generated_at)}</span>
        )}
        right={
          <div className="flex shrink-0 items-center gap-2">
            <span className="hidden text-[10px] text-muted lg:inline">结果缓存约 10 分钟</span>
            <button
              type="button"
              onClick={() => refreshMut.mutate()}
              disabled={refreshMut.isPending}
              className="inline-flex h-8 items-center gap-1.5 rounded-btn border border-border px-2.5 text-xs text-secondary hover:bg-elevated hover:text-foreground transition-colors disabled:cursor-not-allowed disabled:opacity-60 cursor-pointer"
            >
              {refreshMut.isPending
                ? <Loader2 className="h-3.5 w-3.5 animate-spin" />
                : <RefreshCw className="h-3.5 w-3.5" />}
              刷新
            </button>
          </div>
        }
      />

      <div className="min-h-0 flex-1 overflow-y-auto px-4 py-4">
        {faceQ.isLoading ? (
          <div className="grid h-full place-items-center">
            <span className="flex items-center gap-1.5 text-xs text-muted">
              <Loader2 className="h-3.5 w-3.5 animate-spin" />加载中…
            </span>
          </div>
        ) : faceQ.isError ? (
          <div className="grid h-full place-items-center">
            <div className="text-center">
              <div className="text-xs text-danger">加载失败：{errText(faceQ.error)}</div>
              <button
                type="button"
                onClick={() => void faceQ.refetch()}
                className="mt-2 inline-flex h-7 items-center gap-1 rounded-btn border border-border px-2 text-[11px] text-secondary hover:bg-elevated cursor-pointer"
              >
                <RefreshCw className="h-3 w-3" />重试
              </button>
            </div>
          </div>
        ) : face != null ? (
          <>
            {/* 刷新失败（非阻塞：旧面仍在，红条提示可重试） */}
            {refreshMut.isError && (
              <div className="mb-3 flex items-center justify-between gap-3 rounded-lg border border-danger/30 bg-danger/10 px-3 py-2">
                <span className="min-w-0 truncate text-xs text-danger">刷新失败：{errText(refreshMut.error)}</span>
                <button
                  type="button"
                  onClick={() => refreshMut.mutate()}
                  className="inline-flex h-7 shrink-0 items-center gap-1 rounded-btn border border-border px-2 text-[11px] text-secondary hover:bg-elevated cursor-pointer"
                >
                  <RefreshCw className="h-3 w-3" />重试
                </button>
              </div>
            )}
            {/* degraded 黄条（Q3 整面降级 / Q6 部分上游 git 不可达） */}
            {face.degraded && (
              <div className="mb-3 flex items-start gap-1.5 rounded-lg border border-warning/30 bg-warning/10 px-3 py-2 text-xs text-warning">
                <TriangleAlert className="mt-px h-3.5 w-3.5 shrink-0" />
                <span className="leading-relaxed">
                  {face.note ?? '上游面降级：部分数据不可用（docs/upstream 缺失或 git 离线），恢复后点「刷新」重建。'}
                </span>
              </div>
            )}
            {degradedEmpty ? (
              <div className="h-full">
                <EmptyState
                  icon={Unplug}
                  title="上游面不可用（docs/upstream 缺失或离线）"
                  hint="无法读取 upstream-lock / port-trace 或执行只读 git 比对。环境恢复后点击右上角「刷新」强制重建缓存。"
                />
              </div>
            ) : sources.length === 0 ? (
              <div className="h-full">
                <EmptyState
                  icon={GitCompareArrows}
                  title="暂无上游数据"
                  hint="checkpoint 面为空。点击右上角「刷新」重建缓存。"
                />
              </div>
            ) : (
              <div className="mx-auto max-w-4xl space-y-5">
                <section className="space-y-2">
                  <h2 className="text-xs font-semibold text-secondary">
                    上游 checkpoint（{sources.length}）
                  </h2>
                  <div className="grid gap-3 md:grid-cols-2">
                    {sources.map(s => <SourceCard key={s.name} source={s} />)}
                  </div>
                </section>
                {traces.length > 0 && <PortTraceTable traces={traces} />}
              </div>
            )}
          </>
        ) : null}
      </div>
    </div>
  )
}
