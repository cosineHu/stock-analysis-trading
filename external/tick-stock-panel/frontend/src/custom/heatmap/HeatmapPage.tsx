// 板块热力图页（票 M8-03）—— extensions 插槽页：
//   tag 四 tab（概念/行业/区域/特色）+ ECharts treemap（温度着色：红涨 #e05252 系 /
//   绿跌 #3ca37a 系 / 平盘与缺失灰；面积 = member_count 等比、null 等面积；label =
//   板块名 + 涨跌幅）+ 点击板块 → 右侧快照详情侧栏（MVP 无成分下钻——后端
//   top_gainer/top_loser/member_count 如实 null，页面显示板块快照原文并注明）。
// 数据走本仓 /api/heatmap/*（HeatmapController，spec 冻结契约，经 ./api.ts 不解包
// 裸 Map）。degraded 黄条 + 空态/加载/错误沿 ai-research 分区呈现。
// ECharts 实例管理照 vendored useECharts（pages/backtest/charts/useECharts.ts）的
// 初始化/resize/dispose 模式本地复刻，另暴露实例以绑定 treemap 点击选块。
import { useEffect, useMemo, useRef, useState } from 'react'
import * as echarts from 'echarts'
import type { ECharts, EChartsOption, TreemapSeriesOption } from 'echarts'
import { useQuery } from '@tanstack/react-query'
import { AlertTriangle, Flame, Loader2, RefreshCw } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { useChartTheme } from '@/lib/theme'
import { cn } from '@/lib/cn'
import { HeatmapApiError, HEATMAP_TAGS, heatmapApi, heatmapQK, type HeatmapSector, type HeatmapTag } from './api'

/** 涨跌语义色（票面给定色系：红涨 #e05252 / 绿跌 #3ca37a；平盘与缺失灰） */
const UP_RGB: ReadonlyArray<number> = [224, 82, 82]
const DOWN_RGB: ReadonlyArray<number> = [60, 163, 122]
const FLAT_GRAY = 'rgba(148, 163, 184, 0.5)'

/** 涨跌幅 → 面色：幅度映射透明度（|±5%| 封顶），语义红涨绿跌、null/0 灰 */
function escapeHtml(value: string): string {
  return value.replace(/[&<>'"]/g, char => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    "'": '&#39;',
    '"': '&quot;',
  })[char] ?? char)
}

function heatColor(pct: number | null): string {
  if (pct == null || !Number.isFinite(pct) || pct === 0) return FLAT_GRAY
  const rgb = pct > 0 ? UP_RGB : DOWN_RGB
  const mag = Math.min(Math.abs(pct), 5) / 5
  const alpha = 0.5 + 0.45 * mag
  return `rgba(${rgb[0]}, ${rgb[1]}, ${rgb[2]}, ${alpha.toFixed(2)})`
}

function fmtPctPoints(v: number | null): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

/** 涨跌幅文本色（与 treemap 面色同语义） */
function pctColor(v: number | null): string {
  if (v == null || !Number.isFinite(v) || v === 0) return '#94a3b8'
  return v > 0 ? '#e05252' : '#3ca37a'
}

function errText(err: unknown): string {
  if (err instanceof HeatmapApiError) {
    return err.code ? `${err.message}（${err.code}）` : err.message
  }
  return err instanceof Error ? err.message : String(err)
}

/** treemap 数据节点（code/pct/memberCount 为自定义载荷，点击回调取回板块） */
interface TreemapNode {
  name: string
  /** 面积权重：member_count 等比；null → 1（等面积） */
  value: number
  code: string
  pct: number | null
  memberCount: number | null
  itemStyle: { color: string }
}

/**
 * ECharts 实例管理（vendored pages/backtest/charts/useECharts.ts 的初始化/
 * resize/dispose 模式照抄——扩展本地复刻以暴露实例绑定 treemap 点击事件）。
 */
function useHeatmapChart(
  option: EChartsOption | null,
  onPickSector: (code: string) => void,
  deps: unknown[] = [],
) {
  // 容器经回调 ref 就绪态驱动初始化（用户反馈 2026-09-13 修）：图表容器在数据
  // 到达后才挂载（sectors 空时渲染空态），挂载时 ref 为 null 的初始化竞态会让
  // ECharts 永不 init——改为 callback ref + [container] 依赖，容器出现即建实例。
  const [container, setContainer] = useState<HTMLDivElement | null>(null)
  const instanceRef = useRef<ECharts | null>(null)
  const pickRef = useRef(onPickSector)
  pickRef.current = onPickSector

  useEffect(() => {
    if (!container) return
    const instance = echarts.init(container, undefined, { renderer: 'canvas' })
    instanceRef.current = instance
    instance.on('click', (params: unknown) => {
      const p = params as { data?: { code?: unknown } }
      const code = p?.data?.code
      if (typeof code === 'string' && code) pickRef.current(code)
    })
    const resizeObserver = new ResizeObserver(() => instanceRef.current?.resize())
    resizeObserver.observe(container)
    return () => {
      resizeObserver.disconnect()
      instanceRef.current?.dispose()
      instanceRef.current = null
    }
  }, [container])

  useEffect(() => {
    if (!instanceRef.current || !option) return
    instanceRef.current.setOption(option, { notMerge: true })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [option, ...deps])

  return setContainer
}

/** 详情侧栏键值行 */
function DetailRow({ label, value, mono = true, valueClass }: {
  label: string
  value: string
  mono?: boolean
  valueClass?: string
}) {
  return (
    <div className="flex items-center justify-between gap-2 border-b border-border/40 px-3 py-1.5 last:border-b-0">
      <span className="text-[10px] text-muted">{label}</span>
      <span className={cn('truncate text-[11px] text-foreground', mono && 'font-mono', valueClass)} title={value}>
        {value}
      </span>
    </div>
  )
}

export function HeatmapPage() {
  const [tag, setTag] = useState<HeatmapTag>('industry')
  const [selectedCode, setSelectedCode] = useState<string | null>(null)
  const ct = useChartTheme()

  const q = useQuery({
    queryKey: heatmapQK.sectors(tag),
    queryFn: () => heatmapApi.sectors(tag),
  })

  const sectors = q.data?.sectors ?? []
  const selected: HeatmapSector | null =
    sectors.find(s => s.code === selectedCode) ?? null

  const pickSector = (code: string) => setSelectedCode(cur => (cur === code ? null : code))

  const option = useMemo<EChartsOption | null>(() => {
    if (sectors.length === 0) return null
    const nodes: TreemapNode[] = sectors.map(s => ({
      name: s.name,
      value: s.member_count != null && s.member_count > 0 ? s.member_count : 1,
      code: s.code,
      pct: s.change_pct,
      memberCount: s.member_count,
      itemStyle: { color: heatColor(s.change_pct) },
    }))
    return {
      animation: false,
      tooltip: {
        trigger: 'item',
        backgroundColor: ct.tooltipBg,
        borderColor: ct.tooltipBorder,
        textStyle: { color: ct.tooltipText, fontSize: 12 },
        formatter: (params: unknown) => {
          const p = params as { name?: string; data?: { pct?: number | null; memberCount?: number | null } }
          const pct = p.data?.pct
          const count = p.data?.memberCount
          const lines = [`<div style="font-weight:600;margin-bottom:2px">${escapeHtml(p.name ?? '')}</div>`]
          if (pct != null) {
            lines.push(`<div>涨跌幅 <span style="font-family:monospace;color:${pctColor(pct)}">${fmtPctPoints(pct)}</span></div>`)
          } else {
            lines.push('<div>涨跌幅数据缺失</div>')
          }
          lines.push(`<div style="color:${ct.tooltipText};opacity:0.65">成员数 ${count != null ? count : '—'}</div>`)
          return lines.join('')
        },
      },
      series: [
        {
          type: 'treemap',
          name: '板块热度',
          data: nodes as unknown as TreemapSeriesOption['data'],
          roam: false,
          nodeClick: false,
          breadcrumb: { show: false },
          left: 4,
          right: 4,
          top: 4,
          bottom: 4,
          itemStyle: { borderColor: ct.border, borderWidth: 1, gapWidth: 1 },
          label: {
            show: true,
            fontSize: 11,
            color: '#fff',
            textBorderColor: 'rgba(0, 0, 0, 0.35)',
            formatter: (params: unknown) => {
              const p = params as { name?: string; data?: { pct?: number | null } }
              const pct = p.data?.pct
              if (pct == null) return p.name ?? ''
              return `${p.name ?? ''}\n${fmtPctPoints(pct)}`
            },
          },
        },
      ],
    }
  }, [sectors, ct])

  const chartRef = useHeatmapChart(option, pickSector, [option])

  const switchTag = (next: HeatmapTag) => {
    setTag(next)
    setSelectedCode(null)
  }

  return (
    <div className="flex h-full flex-col">
      <PageHeader
        title="板块热力"
        subtitle="THS 板块指数热度面（温度=涨跌幅，60s 缓存）——数据源 fuyao，无 key 时降级空态"
        right={
          <button
            type="button"
            onClick={() => q.refetch()}
            className="inline-flex h-8 items-center gap-1.5 rounded-btn border border-border px-2.5 text-xs text-secondary hover:bg-elevated hover:text-foreground transition-colors cursor-pointer"
          >
            <RefreshCw className="h-3.5 w-3.5" />刷新
          </button>
        }
      />

      {/* tag 四 tab */}
      <div className="flex items-center gap-1.5 border-b border-border px-5 py-2">
        {HEATMAP_TAGS.map(t => (
          <button
            key={t.value}
            type="button"
            onClick={() => switchTag(t.value)}
            className={cn(
              'h-7 rounded-full border px-3 text-xs transition-colors cursor-pointer',
              tag === t.value
                ? 'border-accent/40 bg-accent/10 font-medium text-accent'
                : 'border-border text-secondary hover:bg-elevated hover:text-foreground',
            )}
          >
            {t.label}
          </button>
        ))}
      </div>

      <div className="flex min-h-0 flex-1 flex-col gap-3 overflow-y-auto p-4 lg:flex-row">
        {/* ── 左：treemap + 降级/错误/空态 ─────────────── */}
        <div className="min-w-0 flex-1 space-y-2">
          {q.isError && (
            <div className="flex items-center justify-between gap-3 rounded-lg border border-danger/30 bg-danger/10 px-3 py-2">
              <span className="min-w-0 truncate text-xs text-danger">加载失败：{errText(q.error)}</span>
              <button
                type="button"
                onClick={() => q.refetch()}
                className="inline-flex h-7 shrink-0 items-center gap-1 rounded-btn border border-border px-2 text-[11px] text-secondary hover:bg-elevated cursor-pointer"
              >
                <RefreshCw className="h-3 w-3" />重试
              </button>
            </div>
          )}
          {q.data?.degraded && (
            <div className="flex items-start gap-2 rounded-lg border border-warning/30 bg-warning/10 px-3 py-2">
              <AlertTriangle className="mt-px h-3.5 w-3.5 shrink-0 text-warning" />
              <div className="min-w-0 text-xs text-warning">
                数据降级{q.data.note ? `：${q.data.note}` : '（上游暂不可用，稍后重试）'}
              </div>
            </div>
          )}

          <div className="rounded-xl border border-border bg-surface/40 p-2">
            {q.isPending ? (
              <div className="flex h-[420px] items-center justify-center gap-2 text-xs text-muted">
                <Loader2 className="h-4 w-4 animate-spin" />加载中…
              </div>
            ) : sectors.length === 0 ? (
              <div className="h-[420px]">
                <EmptyState
                  icon={Flame}
                  title="暂无板块热度数据"
                  hint={q.data?.note ?? '上游未返回可用板块行情（无 fuyao key 或数据未就绪时会降级为空态）'}
                />
              </div>
            ) : (
              <div ref={chartRef} className="h-[420px]" />
            )}
          </div>

          {q.data && sectors.length > 0 && (
            <div className="flex flex-wrap items-center justify-between gap-2 px-1 text-[10px] text-muted">
              <span>
                面积=成员数{sectors.some(s => s.member_count == null) ? '（缺失时等面积）' : ''} ·
                红=涨 / 绿=跌 / 灰=平盘或缺失 · 点击板块查看快照详情
              </span>
              <span>快照时间 {q.data.generated_at.slice(0, 19).replace('T', ' ')}</span>
            </div>
          )}
        </div>

        {/* ── 右：板块快照详情侧栏 ────────────────────── */}
        <aside className="w-full shrink-0 lg:w-72">
          <div className="overflow-hidden rounded-xl border border-border bg-surface/40">
            <div className="border-b border-border/60 px-3 py-2 text-xs font-semibold text-foreground">
              板块详情
            </div>
            {selected == null ? (
              <div className="px-3 py-8 text-center text-[11px] leading-relaxed text-muted">
                点击左侧 treemap 板块
                <br />查看该板块快照原文
              </div>
            ) : (
              <>
                <div className="px-3 py-2">
                  <div className="text-sm font-medium text-foreground">{selected.name}</div>
                  <div className="mt-0.5 font-mono text-[10px] text-muted">{selected.code}</div>
                </div>
                <DetailRow
                  label="涨跌幅"
                  value={fmtPctPoints(selected.change_pct)}
                  valueClass="font-semibold"
                />
                <DetailRow
                  label="温度（MVP=涨跌幅等权）"
                  value={fmtPctPoints(selected.temp)}
                />
                <DetailRow label="成员数" value={selected.member_count != null ? String(selected.member_count) : '—'} />
                <DetailRow label="领涨股" value={selected.top_gainer ?? '—'} />
                <DetailRow label="领跌股" value={selected.top_loser ?? '—'} />
                <div className="border-t border-border/40 px-3 py-2 text-[10px] leading-relaxed text-muted">
                  MVP 不做成分下钻（fuyao 动态限流，批量优先）——成员数/领涨领跌如实缺省，待后续接入成分端点。
                </div>
              </>
            )}
          </div>
        </aside>
      </div>
    </div>
  )
}
