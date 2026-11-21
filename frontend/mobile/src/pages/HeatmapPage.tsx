import { useEffect, useMemo, useRef, useState } from 'react'
import type { CSSProperties } from 'react'
// echarts 按需注册（Q1 分包配套）：全量 `import * as echarts` 会让本页 chunk
// 背上 ~1.1MB；treemap + tooltip + canvas 三件套按需挂载后缩到 ~1/5。
import { init, use as registerECharts } from 'echarts/core'
import { TreemapChart } from 'echarts/charts'
import { TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { ECharts, EChartsCoreOption } from 'echarts/core'
import type { TreemapSeriesOption } from 'echarts/charts'

// 别名 registerECharts：直接叫 use 会被 React hooks 命名约定 lint 误判（rules-of-hooks）
registerECharts([TreemapChart, TooltipComponent, CanvasRenderer])
import { useQuery } from '@tanstack/react-query'
import { Flame, RefreshCw, TriangleAlert } from 'lucide-react'
import { SpinLoading } from 'antd-mobile'
import { ApiError } from '../api/client'
import { HEATMAP_TAGS, heatmapApi, type HeatmapSector, type HeatmapTag } from '../api/heatmap'
import { cnDateTimeFromUtc } from '../lib/format'

// 板块热力图页（M9 票05，桌面 heatmap 移动布局 /m/heatmap）：
//   tag 四 tab（概念/行业/区域/特色）+ ECharts treemap（温度着色：红涨 #e05252 系 /
//   绿跌 #3ca37a 系 / 平盘与缺失灰；面积 = member_count 等比、null 等面积；label =
//   板块名 + 涨跌幅）+ 点击板块 → 图下快照详情卡（MVP 无成分下钻，后端
//   top_gainer/top_loser/member_count 如实 null）。degraded 黄条 + 空态（无 fuyao
//   key 语义——当前后端配 key 出真数据）沿桌面分区呈现。
// ECharts 实例管理照桌面 vendored useECharts 的 init/resize/dispose 模式本地复刻，
// 并暴露实例绑定 treemap 点击选块（zrender 触摸事件即移动端 tap）。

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
  if (err instanceof ApiError) return err.code ? `${err.message}（${err.code}）` : err.message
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
 * ECharts 实例管理（桌面 pages/backtest/charts/useECharts 的 init/resize/dispose
 * 模式照抄——本地复刻以暴露实例绑定 treemap 点击事件）。
 */
function useHeatmapChart(option: EChartsCoreOption | null, onPickSector: (code: string) => void) {
  const containerRef = useRef<HTMLDivElement>(null)
  const instanceRef = useRef<ECharts | null>(null)
  const pickRef = useRef(onPickSector)
  pickRef.current = onPickSector

  // 数据就绪翻转驱动 init：原 [] 依赖有冷装载竞态——首挂载 isPending 时
  // 条件渲染还没有容器 div，effect 空跑早退；数据到达 div 出现后 effect
  // 不再重跑 → canvas 永不创建（仅 react-query 缓存命中的 remount 碰巧
  // 工作，2026-11-16 真数据目检抓到）。
  const chartReady = option != null
  useEffect(() => {
    if (!chartReady || instanceRef.current || !containerRef.current) return
    const container = containerRef.current
    const instance = init(container, undefined, { renderer: 'canvas' })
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
      instance.dispose()
      instanceRef.current = null
    }
  }, [chartReady])

  useEffect(() => {
    if (!instanceRef.current || !option) return
    instanceRef.current.setOption(option, { notMerge: true })
  }, [option])

  return containerRef
}

function DetailRow({
  label,
  value,
  valueClass,
  style,
}: {
  label: string
  value: string
  valueClass?: string
  style?: CSSProperties
}) {
  return (
    <div className="flex items-center justify-between gap-2 border-b border-slate-800 px-3 py-1.5 last:border-b-0">
      <span className="shrink-0 text-[10px] text-slate-500">{label}</span>
      <span className={`truncate text-[11px] text-slate-100 ${valueClass ?? ''}`} style={style} title={value}>
        {value}
      </span>
    </div>
  )
}

export default function HeatmapPage() {
  const [tag, setTag] = useState<HeatmapTag>('industry')
  const [selectedCode, setSelectedCode] = useState<string | null>(null)

  const q = useQuery({
    queryKey: ['heatmap', 'sectors', tag],
    queryFn: () => heatmapApi.sectors(tag),
  })

  const sectors = q.data?.sectors ?? []
  const selected: HeatmapSector | null = sectors.find(s => s.code === selectedCode) ?? null

  const pickSector = (code: string) => setSelectedCode(cur => (cur === code ? null : code))

  const option = useMemo<EChartsCoreOption | null>(() => {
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
        confine: true, // 移动端 tooltip 不得溢出视口
        backgroundColor: '#1e293b',
        borderColor: '#334155',
        textStyle: { color: '#e2e8f0', fontSize: 12 },
        formatter: (params: unknown) => {
          const p = params as { name?: string; data?: { pct?: number | null; memberCount?: number | null } }
          const pct = p.data?.pct
          const count = p.data?.memberCount
          const lines = [`<div style="font-weight:600;margin-bottom:2px">${escapeHtml(p.name ?? '')}</div>`]
          if (pct != null) {
            lines.push(
              `<div>涨跌幅 <span style="font-family:monospace;color:${pctColor(pct)}">${fmtPctPoints(pct)}</span></div>`,
            )
          } else {
            lines.push('<div>涨跌幅数据缺失</div>')
          }
          lines.push(`<div style="opacity:0.65">成员数 ${count != null ? count : '—'}</div>`)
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
          itemStyle: { borderColor: '#334155', borderWidth: 1, gapWidth: 1 },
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
  }, [sectors])

  const chartRef = useHeatmapChart(option, pickSector)

  const switchTag = (next: HeatmapTag) => {
    setTag(next)
    setSelectedCode(null)
  }

  return (
    <div className="space-y-3">
      {/* tag 四 tab */}
      <div className="grid grid-cols-4 gap-1.5">
        {HEATMAP_TAGS.map(t => (
          <button
            key={t.value}
            type="button"
            onClick={() => switchTag(t.value)}
            className={
              t.value === tag
                ? 'rounded-full border border-sky-500/40 bg-sky-500/10 px-2 py-1.5 text-xs font-medium text-sky-400'
                : 'rounded-full border border-slate-700 px-2 py-1.5 text-xs text-slate-400 active:bg-slate-800'
            }
          >
            {t.label}
          </button>
        ))}
      </div>

      {q.isError && (
        <div className="flex items-center justify-between gap-3 rounded-xl border border-red-500/30 bg-red-500/10 px-3 py-2">
          <span className="min-w-0 truncate text-xs text-red-400">加载失败：{errText(q.error)}</span>
          <button
            type="button"
            onClick={() => void q.refetch()}
            className="inline-flex h-7 shrink-0 items-center gap-1 rounded-lg border border-slate-700 px-2 text-[11px] text-slate-400 active:bg-slate-800"
          >
            <RefreshCw className="h-3 w-3" />
            重试
          </button>
        </div>
      )}

      {/* degraded 黄条（200 + degraded=true + 空 sectors + note） */}
      {q.data?.degraded && (
        <div className="flex items-start gap-2 rounded-xl border border-amber-500/30 bg-amber-500/10 px-3 py-2">
          <TriangleAlert className="mt-px h-3.5 w-3.5 shrink-0 text-amber-400" />
          <div className="min-w-0 text-xs text-amber-400">
            数据降级{q.data.note ? `：${q.data.note}` : '（上游暂不可用，稍后重试）'}
          </div>
        </div>
      )}

      <div className="rounded-xl border border-slate-800 bg-slate-900/40 p-2">
        {q.isPending ? (
          <div className="flex h-[360px] items-center justify-center gap-2 text-xs text-slate-500">
            <SpinLoading style={{ '--size': '18px' }} /> 加载中…
          </div>
        ) : sectors.length === 0 ? (
          <div className="flex h-[360px] flex-col items-center justify-center gap-2 px-6 text-center">
            <Flame className="h-7 w-7 text-slate-600" />
            <div className="text-sm text-slate-400">暂无板块热度数据</div>
            <div className="text-[11px] leading-relaxed text-slate-500">
              {q.data?.note ?? '上游未返回可用板块行情（无 fuyao key 或数据未就绪时会降级为空态）'}
            </div>
          </div>
        ) : (
          <div ref={chartRef} className="h-[360px]" />
        )}
      </div>

      {/* 点击板块 → 快照详情卡（桌面右侧栏的移动下置形态） */}
      <div className="overflow-hidden rounded-xl border border-slate-800 bg-slate-900/40">
        <div className="border-b border-slate-800 px-3 py-2 text-xs font-semibold text-slate-100">
          板块详情
        </div>
        {selected == null ? (
          <div className="px-3 py-6 text-center text-[11px] leading-relaxed text-slate-500">
            点击上方热力图板块
            <br />
            查看该板块快照原文
          </div>
        ) : (
          <>
            <div className="px-3 py-2">
              <div className="text-sm font-medium text-slate-100">{selected.name}</div>
              <div className="mt-0.5 font-mono text-[10px] text-slate-500">{selected.code}</div>
            </div>
            <DetailRow
              label="涨跌幅"
              value={fmtPctPoints(selected.change_pct)}
              valueClass="font-semibold font-mono"
              style={{ color: pctColor(selected.change_pct) }}
            />
            <DetailRow label="温度（MVP=涨跌幅等权）" value={fmtPctPoints(selected.temp)} />
            <DetailRow
              label="成员数"
              value={selected.member_count != null ? String(selected.member_count) : '—'}
            />
            <DetailRow label="领涨股" value={selected.top_gainer ?? '—'} />
            <DetailRow label="领跌股" value={selected.top_loser ?? '—'} />
            <div className="border-t border-slate-800 px-3 py-2 text-[10px] leading-relaxed text-slate-500">
              MVP 不做成分下钻（fuyao 动态限流，批量优先）——成员数/领涨领跌如实缺省，待后续接入成分端点。
            </div>
          </>
        )}
      </div>

      {q.data && sectors.length > 0 && (
        <div className="flex flex-wrap items-center justify-between gap-2 px-1 text-[10px] leading-relaxed text-slate-500">
          <span>
            面积=成员数{sectors.some(s => s.member_count == null) ? '（缺失时等面积）' : ''} · 红=涨 /
            绿=跌 / 灰=平盘或缺失 · 点击板块查看快照详情
          </span>
          <span>快照时间 {(cnDateTimeFromUtc(q.data.generated_at) || q.data.generated_at.slice(0, 19).replace('T', ' ')).slice(0, 19)}</span>
        </div>
      )}
    </div>
  )
}
