import { useEffect, useRef } from 'react'
import { init, use as registerECharts } from 'echarts/core'
import { BarChart } from 'echarts/charts'
import { GridComponent, MarkLineComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { ECharts, EChartsCoreOption } from 'echarts/core'
import { buildChipProfile } from '../lib/chipDistribution'
import type { KlineDailyRow } from '../api/watch'

// 筹码分布图（M70，投资科学/同花顺筹码图形态的移动吸收）：横向分箱柱（价格
// 纵轴 · 筹码量横轴）+ 现价标线 + 获利比例读数。数据面 = 日线行内 low/high/
// close/volume，客户端近似计算——本部署无换手率列，老筹码按固定日衰减近似
//（UI 明示口径，各软件数值不具可比性）。样本不足/无量如实空态（不造）。

// 别名 registerECharts：直接叫 use 会被 React hooks 命名约定 lint 判成
// rules-of-hooks error（echarts 的注册函数与 React hook 只是同名，不是 hook）。
// 同仓 AssistantChartCard/MarketPage/RegimePage/HeatmapPage 早已用同一别名。
registerECharts([BarChart, GridComponent, MarkLineComponent, TooltipComponent, CanvasRenderer])

export default function ChipSection({ rows }: { rows: KlineDailyRow[] }) {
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
    if (!chart) return
    const profile = buildChipProfile(
      rows.map(r => ({ date: r.date, low: r.low, high: r.high, close: r.close, volume: r.volume })),
      { binsCount: 48 },
    )
    if (!profile) {
      chart.clear()
      return
    }
    // 价格升序铺 y 轴（横轴=筹码量）
    const prices = profile.bins.map(b => b.price.toFixed(2))
    const chips = profile.bins.map(b => Math.round(b.chips))
    const option: EChartsCoreOption = {
      grid: { left: 52, right: 12, top: 8, bottom: 20 },
      tooltip: {
        trigger: 'axis',
        backgroundColor: '#0f172a',
        borderColor: '#1e293b',
        textStyle: { color: '#e2e8f0', fontSize: 10 },
        valueFormatter: (v: unknown) => (typeof v === 'number' ? v.toLocaleString('zh-CN') : '—'),
      },
      xAxis: {
        type: 'value',
        axisLabel: { fontSize: 9, color: '#64748b', formatter: (v: number) => (v >= 10000 ? `${Math.round(v / 10000)}万` : String(v)) },
        splitLine: { lineStyle: { color: '#1e293b' } },
      },
      yAxis: {
        type: 'category',
        data: prices,
        axisLabel: { fontSize: 9, color: '#64748b', interval: 7 },
        axisLine: { lineStyle: { color: '#334155' } },
        axisTick: { show: false },
      },
      series: [
        {
          type: 'bar',
          data: chips,
          itemStyle: { color: '#38bdf8', opacity: 0.75 },
          barWidth: '100%',
          markLine: {
            silent: true,
            symbol: 'none',
            data: [{ xAxis: 0, lineStyle: { color: 'rgba(148,163,184,0.4)', type: 'dashed', width: 1 } }],
            label: { show: false },
          },
        },
      ],
    }
    chart.setOption(option, true)
  }, [rows])

  // 获利比例读数单独算（不依赖图表实例——空态也要显示口径）
  const profile = buildChipProfile(
    rows.map(r => ({ date: r.date, low: r.low, high: r.high, close: r.close, volume: r.volume })),
    { binsCount: 48 },
  )

  if (!profile) {
    return (
      <div className="mt-2 rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2.5">
        <p className="text-[11px] text-slate-500">筹码分布暂无数据（需日线量价样本充足）</p>
      </div>
    )
  }

  return (
    <div className="mt-2 rounded-xl border border-slate-800 bg-slate-900/60 p-2.5">
      <div className="flex items-center justify-between">
        <p className="text-[12px] font-medium text-slate-300">筹码分布 · 近似口径</p>
        <p className="text-[11px] text-slate-500">
          获利{' '}
          <span className="font-mono text-amber-300">{profile.profitPct}%</span>
          {' '}· 现价 <span className="font-mono text-slate-200">{profile.currentPrice.toFixed(2)}</span>
        </p>
      </div>
      <div ref={ref} style={{ height: 300 }} className="mt-1" />
      <p className="mt-0.5 px-1 text-[10px] leading-relaxed text-slate-600">
        近似口径：日线行无换手率列，老筹码按每日固定衰减 {profile.decay} 近似老化（{profile.days} 个有效交易日参与）；
        各软件筹码口径不一，数值仅供读图参考，不构成投资建议。
      </p>
    </div>
  )
}
