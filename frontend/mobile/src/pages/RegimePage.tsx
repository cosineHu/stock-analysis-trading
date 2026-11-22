import { useEffect, useMemo, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { useSearchParams } from 'react-router-dom'
import { PullToRefresh, SpinLoading } from 'antd-mobile'
import { ChevronDown, ChevronUp, Compass, History, X } from 'lucide-react'
import { init, use as registerECharts } from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { ECharts, EChartsCoreOption } from 'echarts/core'
import { regimeApi } from '../api/regime'
import type { MarketPhase, RegimeRow, RegimeSegment, RegimeState } from '../api/regime'
import Markdown from '../components/Markdown'
import { analysisStrategyApi } from '../api/strategies'
import type { AnalysisStrategyRef } from '../api/strategies'

// 市场环境页（M11-P1 票）：桌面 Regime 页核心能力的移动形态——回答「市场处于
// 情绪周期什么位置、现在该以什么姿态应对」。设计语言吸收上游 MARKET_PHASE_GUIDE
// （每阶段 meaning + action 应对文案）与阈值分位标定思想；不做的部分：echarts
// 历史曲线/驱动指标明细表（留桌面）；主线识别本部署未接入（REGIME-ML-001，
// 恒空不渲染，页脚如实注明）。
// 应对提示为周期语义说明（与上游同款免责口径），非投资建议、不构成荐股。

const PHASE_GUIDE: Record<MarketPhase, { label: string; meaning: string; action: string }> = {
  ice: { label: '冰点', meaning: '高度/宽度/首板同时贴地，亏钱效应极致', action: '观望 · 跟踪率先异动股' },
  ignite: { label: '启动', meaning: '低位放量扩张，晋级率回升', action: '试仓主线 · 快进快出' },
  rally: { label: '主升', meaning: '高度+宽度+晋级率共振', action: '持股 · 顺势而为' },
  climax: { label: '高潮', meaning: '情绪极端宣泄，批量二板+', action: '逐步兑现 · 不追高' },
  ebb: { label: '退潮', meaning: '自高位回落，晋级率坍塌', action: '防守 · 不接力' },
  repair: { label: '修复', meaning: '多空拉锯，无明确方向', action: '轻仓试错 · 控回撤' },
}

// 色板对齐上游 MARKET_PHASE_COLORS / REGIME_STATE_COLORS（dot 用原 hex）
const PHASE_STYLE: Record<MarketPhase, { text: string; bg: string; border: string; dot: string }> = {
  ice: { text: 'text-sky-300', bg: 'bg-sky-500/15', border: 'border-sky-500/40', dot: '#38bdf8' },
  ignite: { text: 'text-amber-300', bg: 'bg-amber-500/15', border: 'border-amber-500/40', dot: '#f59e0b' },
  rally: { text: 'text-red-300', bg: 'bg-red-500/15', border: 'border-red-500/40', dot: '#ef4444' },
  climax: { text: 'text-fuchsia-300', bg: 'bg-fuchsia-500/15', border: 'border-fuchsia-500/40', dot: '#d946ef' },
  ebb: { text: 'text-teal-300', bg: 'bg-teal-500/15', border: 'border-teal-500/40', dot: '#14b8a6' },
  repair: { text: 'text-slate-300', bg: 'bg-slate-500/15', border: 'border-slate-500/40', dot: '#94a3b8' },
}

const STATE_STYLE: Record<RegimeState, { text: string; dot: string }> = {
  strong: { text: 'text-red-400', dot: '#ef4444' },
  lean_strong: { text: 'text-orange-400', dot: '#f97316' },
  range: { text: 'text-slate-400', dot: '#6b7280' },
  lean_weak: { text: 'text-blue-400', dot: '#3b82f6' },
  weak: { text: 'text-emerald-400', dot: '#10b981' },
}

// 驱动指标阈值刻度（上游 market_phase.md：2020-08~2026-08 全市场 1454 交易日
// p10/p60/p90 分位标定的阶段判定阈值，取整引用作参考线；非本仓重拟合）
const METRICS: {
  key: keyof RegimeRow
  label: string
  max: number
  fmt?: 'pct'
  marks: { v: number; label: string }[]
}[] = [
  { key: 'max_consecutive', label: '连板高度', max: 12, marks: [{ v: 4, label: '冰4' }, { v: 7, label: '主升7' }] },
  { key: 'ge2_count', label: '2板+宽度', max: 60, marks: [{ v: 6, label: '冰6' }, { v: 15, label: '主升15' }, { v: 50, label: '高潮50' }] },
  { key: 'first_board', label: '首板家数', max: 240, marks: [{ v: 24, label: '冰24' }, { v: 220, label: '高潮220' }] },
  { key: 'promo_rate', label: '晋级率', max: 0.4, fmt: 'pct', marks: [{ v: 0.15, label: '退15%' }, { v: 0.23, label: '主升23%' }, { v: 0.3, label: '强30%' }] },
  { key: 'seal_rate', label: '封板率', max: 1, fmt: 'pct', marks: [{ v: 0.57, label: '双弱57%' }] },
]

function fmtInt(v: number | null | undefined): string {
  if (v == null || Number.isNaN(v)) return '—'
  return Math.round(v).toLocaleString('zh-CN')
}

/** 元 → 亿/万亿（成交额人性化，缺料 —） */
function fmtAmount(v: number | null | undefined): string {
  if (v == null || Number.isNaN(v)) return '—'
  if (v >= 1e12) return `${(v / 1e12).toFixed(2)}万亿`
  if (v >= 1e8) return `${(v / 1e8).toFixed(0)}亿`
  return String(Math.round(v))
}

function fmtPctNum(v: number | null | undefined): string {
  if (v == null || Number.isNaN(v)) return '—'
  return `${(v * 100).toFixed(1)}%`
}

function GridCell({ label, value, tone }: { label: string; value: string; tone?: string }) {
  return (
    <div className="rounded-lg bg-slate-800/30 px-2 py-1.5">
      <p className="text-[10px] text-slate-500">{label}</p>
      <p className={`font-mono text-[13px] ${tone ?? 'text-slate-200'}`}>{value}</p>
    </div>
  )
}

/** 驱动指标条：当前值填充 + 阈值刻度线（当前值缺失如实空条） */
function MetricBar({ row, m }: { row: RegimeRow; m: (typeof METRICS)[number] }) {
  const raw = row[m.key]
  const v = raw == null || Number.isNaN(raw) ? null : Number(raw)
  const shown = m.fmt === 'pct' ? fmtPctNum(v) : fmtInt(v)
  return (
    <div className="py-1.5">
      <div className="mb-1 flex items-baseline justify-between">
        <span className="text-[11px] text-slate-400">{m.label}</span>
        <span className="font-mono text-[13px] text-slate-100">{shown}</span>
      </div>
      <div className="relative h-1.5 rounded bg-slate-800">
        {v != null && (
          <div
            className="absolute inset-y-0 left-0 rounded bg-sky-500/60"
            style={{ width: `${Math.min(100, (v / m.max) * 100)}%` }}
          />
        )}
        {m.marks.map(k => (
          <div
            key={k.label}
            className="absolute -top-0.5 h-2.5 w-px bg-amber-400/70"
            style={{ left: `${Math.min(100, (k.v / m.max) * 100)}%` }}
            title={k.label}
          />
        ))}
      </div>
      <div className="mt-0.5 flex justify-end gap-2">
        {m.marks.map(k => (
          <span key={k.label} className="text-[9px] text-amber-400/60">{k.label}</span>
        ))}
      </div>
    </div>
  )
}

/** 策略框架卡：行 = 轻量元数据；展开才取 instructions 全文（analysis-strategies/{name}） */
function StrategyCard({ row, phaseDot }: { row: AnalysisStrategyRef; phaseDot: string }) {
  const [open, setOpen] = useState(false)
  const detailQ = useQuery({
    queryKey: ['analysis-strategy', row.name],
    queryFn: () => analysisStrategyApi.detail(row.name),
    enabled: open,
    staleTime: 600_000,
  })
  return (
    <div className="rounded-lg border border-slate-800 bg-slate-800/30">
      <button
        type="button"
        onClick={() => setOpen(v => !v)}
        className="w-full p-2.5 text-left active:bg-slate-800/60"
      >
        <div className="flex items-center gap-1.5">
          <span className="h-1.5 w-1.5 shrink-0 rounded-full" style={{ background: phaseDot }} />
          <span className="text-[12px] font-medium text-slate-200">{row.display_name}</span>
          <span className="rounded bg-slate-800 px-1 py-0.5 text-[9px] text-slate-500">{row.category}</span>
          <span className="ml-auto text-slate-600">
            {open ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
          </span>
        </div>
        <p className="mt-1 line-clamp-2 text-[10px] leading-relaxed text-slate-500">{row.description}</p>
      </button>
      {open && (
        <div className="border-t border-slate-800/60 px-2.5 py-2">
          {detailQ.isPending && <p className="text-[10px] text-slate-600">加载方法论…</p>}
          {detailQ.isError && (
            <p className="text-[10px] text-rose-400/80">{detailQ.error?.message ?? '加载失败'}</p>
          )}
          {detailQ.data && (
            <>
              {/* DSA yaml 原文即 markdown（##/**）——结构化渲染（原裸 pre 渲染同款裸文本问题） */}
              <div className="text-[11px] leading-relaxed text-slate-300">
                <Markdown>{detailQ.data.instructions}</Markdown>
              </div>
              {row.aliases.length > 0 && (
                <p className="mt-1.5 text-[9px] text-slate-600">别名：{row.aliases.join(' · ')}</p>
              )}
            </>
          )}
        </div>
      )}
    </div>
  )
}

/**
 * 环境时光机（M13-P1）：287 天环境时序的消费面——后端 /api/regime/history
 * 已在（本票零后端改动）。段控 30/60/120 → 逐日紧凑行（倒序，最新在上）→
 * 点行「回到那一天」展开当日全景 + 与今日对比。diff 只并置数值增减（箭头
 * 中性着色，不语义化好坏——评价留给用户，M13 红线：不评对错）。
 * anchorDate = P4 时间锚（日报/快照 ?date= 跳转），选中即定位高亮。
 */
const DIFF_KEYS: { key: keyof RegimeRow; label: string; fmt?: 'pct' | 'amount' }[] = [
  { key: 'score', label: '综合分' },
  { key: 'limit_up', label: '涨停' },
  { key: 'limit_down', label: '跌停' },
  { key: 'up_count', label: '上涨' },
  { key: 'down_count', label: '下跌' },
  { key: 'total_amount', label: '成交额', fmt: 'amount' },
  { key: 'above_ma20_pct', label: '站上MA20', fmt: 'pct' },
]

function diffValue(fmt: 'pct' | 'amount' | undefined, v: number | null | undefined): string {
  if (v == null || Number.isNaN(v)) return '—'
  if (fmt === 'pct') return fmtPctNum(v)
  if (fmt === 'amount') return fmtAmount(v)
  return fmtInt(v)
}

function HistorySection({ today, anchorDate }: { today: RegimeRow | null; anchorDate: string | null }) {
  const [limit, setLimit] = useState(30)
  const [selected, setSelected] = useState<string | null>(anchorDate)
  const histQ = useQuery({
    queryKey: ['regime-history', limit],
    queryFn: () => regimeApi.history(limit),
    staleTime: 300_000,
  })
  // P4 锚点变化（同页再次跳转）→ 跟随定位
  useEffect(() => {
    if (anchorDate) setSelected(anchorDate)
  }, [anchorDate])

  const rowsDesc = useMemo(() => [...(histQ.data?.rows ?? [])].reverse(), [histQ.data])
  const selRow = useMemo(
    () => histQ.data?.rows.find(r => r.date === selected) ?? null,
    [histQ.data, selected],
  )

  return (
    <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="mb-2 flex items-center justify-between">
        <h2 className="flex items-center gap-1.5 text-[13px] font-medium text-slate-300">
          <History className="h-3.5 w-3.5" /> 环境历史 · 回到那一天
        </h2>
        <div className="flex gap-1">
          {[30, 60, 120].map(n => (
            <button
              key={n}
              type="button"
              onClick={() => { setLimit(n); setSelected(null) }}
              className={`rounded-full border px-2 py-0.5 text-[10px] ${
                limit === n
                  ? 'border-sky-500/50 bg-sky-500/15 text-sky-300'
                  : 'border-slate-700 text-slate-500 active:bg-slate-800'
              }`}
            >
              {n}天
            </button>
          ))}
        </div>
      </div>

      {histQ.isPending && <p className="py-3 text-center text-[11px] text-slate-600">加载历史…</p>}
      {histQ.isError && (
        <p className="text-[11px] text-rose-400/80">{histQ.error?.message ?? '加载失败'}</p>
      )}

      {/* [M22] 情绪历史曲线（开盘啦市场情绪页形态的吸收；echarts 按需 lazy——
          本页为 lazy 路由 chunk，不进首屏，原「曲线留桌面」的首屏体积顾虑不再成立）。
          双线：情绪综合分（左轴 0-100）+ 晋级率（右轴 %，null 断线——小样本不造）。
          数据面 = 时光机同一 regime history 时序（零后端改动）。 */}
      {rowsDesc.length > 0 && <EmotionCurve rowsAsc={rowsDesc} />}

      {/* 选中日全景 + 与今日对比（today=latest 缺席时只显当日不显 diff） */}
      {selRow && (
        <div className="mb-2 rounded-lg border border-sky-500/30 bg-sky-500/5 p-2.5">
          <div className="flex items-center justify-between">
            <div className="flex items-center gap-1.5">
              <span
                className="h-2 w-2 rounded-full"
                style={{ background: (PHASE_STYLE[selRow.phase] ?? PHASE_STYLE.repair).dot }}
              />
              <span className={`text-[13px] font-medium ${(PHASE_STYLE[selRow.phase] ?? PHASE_STYLE.repair).text}`}>
                {(PHASE_GUIDE[selRow.phase] ?? PHASE_GUIDE.repair).label}
              </span>
              <span className="font-mono text-[11px] text-slate-400">{selRow.date}</span>
            </div>
            <button type="button" onClick={() => setSelected(null)} className="text-slate-500 active:text-slate-300">
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
          <div className="mt-1.5 grid grid-cols-4 gap-1.5">
            <GridCell label="综合分" value={fmtInt(selRow.score)} />
            <GridCell label="涨停" value={fmtInt(selRow.limit_up)} tone="text-red-400" />
            <GridCell label="跌停" value={fmtInt(selRow.limit_down)} tone="text-emerald-400" />
            <GridCell label="成交" value={fmtAmount(selRow.total_amount)} />
          </div>
          {today && today.date !== selRow.date && (
            <div className="mt-2 border-t border-slate-800/60 pt-2">
              <p className="mb-1 text-[10px] text-slate-500">
                与今日（{today.date} · {(PHASE_GUIDE[today.phase] ?? PHASE_GUIDE.repair).label}）对比
                ——数值并置非对错评判
              </p>
              <div className="space-y-0.5">
                {DIFF_KEYS.map(({ key, label, fmt }) => {
                  const a = Number(selRow[key])
                  const b = Number(today[key])
                  const okA = a != null && !Number.isNaN(a)
                  const okB = b != null && !Number.isNaN(b)
                  const delta = okA && okB ? a - b : null
                  return (
                    <div key={String(key)} className="flex items-center justify-between text-[11px]">
                      <span className="text-slate-500">{label}</span>
                      <span className="flex items-center gap-1.5 font-mono">
                        <span className="text-slate-200">{diffValue(fmt, a)}</span>
                        {delta != null && delta !== 0 && (
                          <span className={delta > 0 ? 'text-amber-300' : 'text-sky-300'}>
                            {delta > 0 ? '▲' : '▼'}
                          </span>
                        )}
                        <span className="w-20 text-right text-slate-500">
                          {delta == null ? '今日缺料' : diffValue(fmt, b)}
                        </span>
                      </span>
                    </div>
                  )
                })}
                {today.phase !== selRow.phase && (
                  <div className="flex items-center justify-between text-[11px]">
                    <span className="text-slate-500">阶段</span>
                    <span className="font-mono text-slate-300">
                      {(PHASE_GUIDE[selRow.phase] ?? PHASE_GUIDE.repair).label} →{' '}
                      {(PHASE_GUIDE[today.phase] ?? PHASE_GUIDE.repair).label}
                    </span>
                  </div>
                )}
              </div>
            </div>
          )}
        </div>
      )}
      {selected != null && !selRow && histQ.isSuccess && (
        <p className="mb-2 rounded-lg border border-amber-500/30 bg-amber-500/10 px-2.5 py-1.5 text-[10px] text-amber-300/90">
          锚定日期 {selected} 不在最近 {limit} 天窗口内——可切 120 天窗口查看
        </p>
      )}

      {/* 逐日紧凑行（倒序） */}
      <div className="max-h-72 space-y-0.5 overflow-y-auto">
        {rowsDesc.map(r => {
          const st2 = PHASE_STYLE[r.phase] ?? PHASE_STYLE.repair
          const isSel = r.date === selected
          const isToday = today != null && r.date === today.date
          return (
            <button
              key={r.date}
              type="button"
              onClick={() => setSelected(isSel ? null : r.date)}
              className={`flex w-full items-center justify-between rounded-md px-2 py-1 text-left ${
                isSel ? 'bg-sky-500/10 ring-1 ring-sky-500/40' : 'active:bg-slate-800/60'
              }`}
            >
              <span className="flex min-w-0 items-center gap-1.5">
                <span className="h-1.5 w-1.5 shrink-0 rounded-full" style={{ background: st2.dot }} />
                <span className="font-mono text-[11px] text-slate-400">{r.date.slice(5)}</span>
                <span className={`text-[11px] ${st2.text}`}>{(PHASE_GUIDE[r.phase] ?? PHASE_GUIDE.repair).label}</span>
                {isToday && (
                  <span className="rounded border border-slate-600 px-1 text-[9px] leading-none text-slate-400">今</span>
                )}
              </span>
              <span className="flex shrink-0 items-center gap-2 font-mono text-[10px] text-slate-500">
                <span>{fmtInt(r.score)}分</span>
                <span className="text-red-400/80">涨{fmtInt(r.limit_up)}</span>
                <span className="text-emerald-400/80">跌{fmtInt(r.limit_down)}</span>
              </span>
            </button>
          )
        })}
        {histQ.isSuccess && rowsDesc.length === 0 && (
          <p className="py-3 text-center text-[11px] text-slate-600">窗口内无环境数据</p>
        )}
      </div>
      <p className="mt-1.5 text-[9px] leading-relaxed text-slate-600">
        逐日环境为盘后管道产物（enriched 聚合）；对比仅并置当时与今日的数值，不构成投资建议。
      </p>
    </section>
  )
}

export default function RegimePage() {
  const [searchParams] = useSearchParams()
  // P4 时间锚：日报/快照 ?date= 跳转定位（同页再跳时依赖 HistorySection 的 effect 跟随）
  const anchorDate = searchParams.get('date')
  const latestQ = useQuery({ queryKey: ['regime-latest'], queryFn: regimeApi.latest, staleTime: 600_000 })
  const statesQ = useQuery({ queryKey: ['regime-states'], queryFn: () => regimeApi.states(60), staleTime: 600_000 })
  const phasesQ = useQuery({ queryKey: ['regime-phases'], queryFn: regimeApi.phases, staleTime: 600_000 })

  const row = latestQ.data?.row ?? null
  const segments = phasesQ.data?.segments ?? []
  const dist = statesQ.data?.distribution ?? []
  // 当前段 = 包含 latest.date 的段（持续天数取段内天数，不自己数日历日）
  const curSeg: RegimeSegment | undefined = row
    ? segments.find(s => s.start <= row.date && row.date <= s.end)
    : undefined
  const reversed = [...segments].reverse()

  const refresh = async () => {
    await Promise.all([latestQ.refetch(), statesQ.refetch(), phasesQ.refetch()])
  }

  return (
    <PullToRefresh onRefresh={refresh}>
      {latestQ.isPending && <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>}
      {latestQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {latestQ.error?.message ?? '加载失败'}
        </p>
      )}

      {latestQ.isSuccess && !row && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          暂无环境数据 · 盘后管道开启 regime 步骤后自动生成（或桌面端手动重算）
        </p>
      )}

      {row && (() => {
        const guide = PHASE_GUIDE[row.phase] ?? PHASE_GUIDE.repair
        const st = PHASE_STYLE[row.phase] ?? PHASE_STYLE.repair
        const stateStyle = STATE_STYLE[row.state] ?? STATE_STYLE.range
        return (
          <>
            {/* 当前阶段大卡：meaning + action（上游 MARKET_PHASE_GUIDE 同源文案） */}
            <section className={`mb-3 rounded-xl border p-4 ${st.border} ${st.bg}`}>
              <div className="flex items-center justify-between">
                <div className="flex items-center gap-2">
                  <span className="h-2.5 w-2.5 rounded-full" style={{ background: st.dot }} />
                  <span className={`text-lg font-semibold ${st.text}`}>{guide.label}</span>
                  <span className="text-[10px] uppercase tracking-wider text-slate-500">{row.phase}</span>
                </div>
                <span className={`rounded border px-1.5 py-0.5 text-[10px] leading-none ${stateStyle.text} border-slate-700`}>
                  <span className="mr-1 inline-block h-1.5 w-1.5 rounded-full align-middle" style={{ background: stateStyle.dot }} />
                  {row.state}
                </span>
              </div>
              <p className="mt-2 text-xs leading-relaxed text-slate-300">{guide.meaning}</p>
              <p className={`mt-1.5 text-[13px] font-medium ${st.text}`}>→ {guide.action}</p>
              <p className="mt-2 text-[10px] text-slate-500">
                {row.date} · 综合分 {row.score}
                {curSeg ? ` · 本段已持续 ${curSeg.days} 天` : ''}
              </p>
              <p className="mt-1 text-[10px] leading-relaxed text-slate-600">
                阶段判定含 EMA 平滑与 2 日确认；应对提示为周期语义说明，非投资建议。
              </p>
            </section>

            {/* 当前阶段适配框架（M12-P1：周期→DSA 分析框架路由；列表来自 latest 载荷，
                详情点开才取。红线：分析框架只讲思路，不荐股——页脚免责同上游口径） */}
            {(latestQ.data?.suggested_strategies ?? []).length > 0 && (
              <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
                <h2 className="mb-0.5 flex items-center gap-1.5 text-[13px] font-medium text-slate-300">
                  <Compass className="h-3.5 w-3.5" /> 当前阶段适配框架
                  <span className="text-[10px] font-normal text-slate-600">
                    {latestQ.data?.suggested_strategies?.length} 套
                  </span>
                </h2>
                <p className="mb-2 text-[10px] text-slate-600">
                  按情绪周期阶段路由的分析方法论（DSA 策略库原文），点卡片展开全文
                </p>
                <div className="space-y-1.5">
                  {(latestQ.data?.suggested_strategies ?? []).map(row => (
                    <StrategyCard key={row.name} row={row} phaseDot={st.dot} />
                  ))}
                </div>
                <p className="mt-1.5 text-[9px] leading-relaxed text-slate-600">
                  分析框架仅供研究参考，非投资建议、不构成标的推荐（不荐股）。
                </p>
              </section>
            )}

            {/* 当日情绪网格 */}
            <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <h2 className="mb-2 text-[13px] font-medium text-slate-300">当日梯队与广度</h2>
              <div className="grid grid-cols-3 gap-1.5">
                <GridCell label="涨停" value={fmtInt(row.limit_up)} tone="text-red-400" />
                <GridCell label="跌停" value={fmtInt(row.limit_down)} tone="text-emerald-400" />
                <GridCell label="炸板" value={fmtInt(row.broken_limit)} tone="text-amber-400" />
                <GridCell label="首板" value={fmtInt(row.first_board)} />
                <GridCell label="2板+" value={fmtInt(row.ge2_count)} />
                <GridCell label="3板+" value={fmtInt(row.ge3_count)} />
                <GridCell label="晋级率" value={fmtPctNum(row.promo_rate)} />
                <GridCell label="封板率" value={fmtPctNum(row.seal_rate)} />
                <GridCell label="最高连板" value={fmtInt(row.max_consecutive)} />
                <GridCell label="上涨" value={fmtInt(row.up_count)} tone="text-red-400" />
                <GridCell label="下跌" value={fmtInt(row.down_count)} tone="text-emerald-400" />
                <GridCell label="站上MA20" value={fmtPctNum(row.above_ma20_pct)} />
              </div>
              <div className="mt-2 border-t border-slate-800/60 pt-2">
                <div className="grid grid-cols-4 gap-1.5">
                  <GridCell label="赚钱" value={fmtInt(row.profit_score)} />
                  <GridCell label="投机" value={fmtInt(row.speculation_score)} />
                  <GridCell label="抗跌" value={fmtInt(row.resilience_score)} />
                  <GridCell label="趋势" value={fmtInt(row.trend_score)} />
                </div>
                <p className="mt-1.5 text-[10px] text-slate-600">
                  成交 {fmtAmount(row.total_amount)} · 4 维综合分 {row.score}
                </p>
              </div>
            </section>

            {/* 驱动指标条（阈值刻度 = 上游 1454 交易日分位标定，参考线非本仓拟合） */}
            <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <h2 className="mb-1 text-[13px] font-medium text-slate-300">驱动指标 · 距切换多远</h2>
              <p className="mb-1 text-[10px] text-slate-600">琥珀刻度线 = 阶段判定阈值（上游全历史分位标定，仅参考）</p>
              {METRICS.map(m => <MetricBar key={m.key} row={row} m={m} />)}
            </section>

            {/* 近 60 日 5 档分布 */}
            {dist.length > 0 && (
              <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
                <h2 className="mb-2 text-[13px] font-medium text-slate-300">
                  近 {statesQ.data?.days ?? 60} 日环境分布
                </h2>
                <div className="flex h-3 overflow-hidden rounded">
                  {dist.map(d => (
                    <div
                      key={d.state}
                      style={{
                        width: `${d.pct}%`,
                        background: STATE_STYLE[d.state]?.dot ?? '#6b7280',
                      }}
                      title={`${d.label} ${d.pct}%`}
                    />
                  ))}
                </div>
                <div className="mt-1.5 flex flex-wrap gap-x-3 gap-y-1">
                  {dist.map(d => (
                    <span key={d.state} className="text-[10px] text-slate-500">
                      <span
                        className="mr-1 inline-block h-1.5 w-1.5 rounded-full align-middle"
                        style={{ background: STATE_STYLE[d.state]?.dot ?? '#6b7280' }}
                      />
                      {d.label} {d.pct}%
                    </span>
                  ))}
                </div>
              </section>
            )}

            {/* 阶段时间线（倒序，当前段高亮；弱档否决语义随阶段如实呈现） */}
            {segments.length > 0 && (
              <section className="mb-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
                <h2 className="mb-2 text-[13px] font-medium text-slate-300">
                  阶段时间线 · {phasesQ.data?.total ?? segments.length} 段
                </h2>
                <ul className="space-y-1.5">
                  {reversed.slice(0, 12).map(s => {
                    const st2 = PHASE_STYLE[s.phase] ?? PHASE_STYLE.repair
                    const isCur = curSeg != null && s.start === curSeg.start
                    return (
                      <li
                        key={s.start}
                        className={`flex items-center justify-between rounded-lg border px-2.5 py-1.5 ${
                          isCur ? `${st2.border} ${st2.bg}` : 'border-slate-800/70'
                        }`}
                      >
                        <div className="flex min-w-0 items-center gap-2">
                          <span className="h-2 w-2 shrink-0 rounded-full" style={{ background: st2.dot }} />
                          <span className={`text-[12px] font-medium ${st2.text}`}>{s.label}</span>
                          {isCur && (
                            <span className="shrink-0 rounded border border-sky-500/40 bg-sky-500/15 px-1 py-0.5 text-[9px] leading-none text-sky-300">
                              当前
                            </span>
                          )}
                        </div>
                        <div className="shrink-0 text-right">
                          <span className="font-mono text-[10px] text-slate-500">
                            {s.start.slice(5)}~{s.end.slice(5)}
                          </span>
                          <span className={`ml-2 font-mono text-[11px] ${st2.text}`}>{s.days}天</span>
                        </div>
                      </li>
                    )
                  })}
                </ul>
                {segments.length > 12 && (
                  <p className="mt-1.5 text-center text-[10px] text-slate-600">
                    仅显示最近 12 段（共 {segments.length} 段）
                  </p>
                )}
              </section>
            )}

            {/* 环境时光机（M13-P1）：历史区 + 回到那一天 + 与今日对比；anchorDate 供 P4 跳转定位 */}
            <HistorySection today={row} anchorDate={anchorDate} />

            <p className="px-1 text-[10px] leading-relaxed text-slate-600">
              数据面：enriched 分区逐日聚合（零外呼）。主线识别依赖 concept/industry
              rank 面，本部署未接入（REGIME-ML-001 如实拒），故无主线榜。历史曲线与
              驱动指标明细表请用桌面端。应对提示非投资建议。
            </p>
          </>
        )
      })()}
    </PullToRefresh>
  )
}

// [M22] 情绪历史曲线：开盘啦市场情绪页核心形态的吸收——周期转折一眼可见
// （时光机列表是逐日对比形态，曲线补趋势视角）。echarts 按需注册（Q1 分包
// 配套，本页 lazy 路由 chunk 内，首屏不受影响）。双线：情绪综合分（4 维
// score，左轴 0-100）+ 晋级率（右轴 %——promo_rate 昨日连板池 <10 家为 null，
// connectNulls=false 断线如实）。阶段转折不画色带（小票克制，tooltip 已带
// phase 判定，后续按需加）。
registerECharts([LineChart, GridComponent, TooltipComponent, CanvasRenderer])

function EmotionCurve({ rowsAsc }: { rowsAsc: RegimeRow[] }) {
  const ref = useRef<HTMLDivElement>(null)
  const chartRef = useRef<ECharts | null>(null)

  useEffect(() => {
    if (!ref.current) return
    const chart = init(ref.current)
    chartRef.current = chart
    return () => {
      chart.dispose()
      chartRef.current = null
    }
  }, [])

  useEffect(() => {
    const chart = chartRef.current
    if (!chart || rowsAsc.length === 0) return
    const dates = rowsAsc.map(r => r.date.slice(5))   // MM-DD
    const option: EChartsCoreOption = {
      grid: { left: 32, right: 34, top: 16, bottom: 22 },
      tooltip: {
        trigger: 'axis',
        backgroundColor: '#0f172a',
        borderColor: '#1e293b',
        textStyle: { color: '#e2e8f0', fontSize: 10 },
        valueFormatter: (v: unknown) => (typeof v === 'number' ? v.toFixed(1) : '—'),
      },
      legend: {
        data: ['情绪分', '晋级率'],
        textStyle: { color: '#94a3b8', fontSize: 10 },
        top: 0,
        right: 4,
        itemWidth: 14,
        itemHeight: 8,
      },
      xAxis: {
        type: 'category',
        data: dates,
        axisLabel: {
          fontSize: 9,
          color: '#64748b',
          interval: Math.max(0, Math.floor(dates.length / 5)),
        },
        axisLine: { lineStyle: { color: '#334155' } },
        axisTick: { show: false },
      },
      yAxis: [
        {
          type: 'value',
          min: 0,
          max: 100,
          axisLabel: { fontSize: 9, color: '#64748b' },
          splitLine: { lineStyle: { color: '#1e293b' } },
        },
        {
          type: 'value',
          min: 0,
          max: 1,
          axisLabel: {
            fontSize: 9,
            color: '#64748b',
            formatter: (v: number) => `${Math.round(v * 100)}%`,
          },
          splitLine: { show: false },
        },
      ],
      series: [
        {
          type: 'line',
          name: '情绪分',
          data: rowsAsc.map(r => r.score),
          smooth: true,
          symbol: 'none',
          lineStyle: { color: '#38bdf8', width: 1.5 },
          itemStyle: { color: '#38bdf8' },
          // M68 热/冷参考带（投资科学指标页形态）：热 ≥70 红雾 / 冷 ≤30 蓝雾
          // + 70/30 虚线基准——参考带是读图辅助，不改数据口径。
          markArea: {
            silent: true,
            data: [
              [{ yAxis: 100, itemStyle: { color: 'rgba(240,68,56,0.14)' } }, { yAxis: 70 }],
              [{ yAxis: 30, itemStyle: { color: 'rgba(56,189,248,0.14)' } }, { yAxis: 0 }],
            ],
          },
          markLine: {
            silent: true,
            symbol: 'none',
            data: [
              { yAxis: 70, label: { show: true, position: 'insideEndTop', fontSize: 9, color: '#f87171', formatter: '热 70' } },
              { yAxis: 30, label: { show: true, position: 'insideEndBottom', fontSize: 9, color: '#38bdf8', formatter: '冷 30' } },
            ],
            lineStyle: { color: 'rgba(148,163,184,0.6)', type: 'dashed', width: 1.2 },
          },
        },
        {
          type: 'line',
          name: '晋级率',
          yAxisIndex: 1,
          data: rowsAsc.map(r => r.promo_rate),
          smooth: true,
          symbol: 'none',
          connectNulls: false,   // null 断线如实（连板池小样本）
          lineStyle: { color: '#f59e0b', width: 1.2 },
          itemStyle: { color: '#f59e0b' },
        },
      ],
    }
    chart.setOption(option)
  }, [rowsAsc])

  return <div ref={ref} style={{ height: 168 }} className="mb-2" />
}
