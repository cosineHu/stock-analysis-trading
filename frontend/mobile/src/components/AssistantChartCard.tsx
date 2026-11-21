import { useEffect, useRef } from 'react'
import { init, use as registerECharts } from 'echarts/core'
import { BarChart, CandlestickChart, LineChart } from 'echarts/charts'
import { GridComponent, MarkLineComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { ECharts, EChartsCoreOption } from 'echarts/core'
import type { AssistantChartPayload } from '../lib/assistantCharts'
import { dailyKlineOption, intradayOption } from '../lib/assistantCharts'

// M57 助手附图卡（tool_result.charts 的移动渲染面）：echarts 按需注册（分包同
// RegimePage/HeatmapPage 惯例）——日K蜡烛+量柱双栅格 / 分时折线+昨收基准线。
// option 全部由 lib/assistantCharts.ts 纯函数构建（node:test 锁语义），本组件
// 只负责 init/setOption/resize/dispose 生命周期。

registerECharts([CandlestickChart, LineChart, BarChart, GridComponent, MarkLineComponent, TooltipComponent, CanvasRenderer])

export function AssistantChartCard({ chart }: { chart: AssistantChartPayload }) {
  const ref = useRef<HTMLDivElement | null>(null)
  const chartRef = useRef<ECharts | null>(null)

  useEffect(() => {
    const el = ref.current
    if (el == null) return
    const instance = init(el)
    chartRef.current = instance
    const ro = new ResizeObserver(() => instance.resize())
    ro.observe(el)
    return () => {
      ro.disconnect()
      instance.dispose()
      chartRef.current = null
    }
  }, [])

  useEffect(() => {
    const option = chart.kind === 'daily_kline' ? dailyKlineOption(chart) : intradayOption(chart)
    if (option == null) return
    chartRef.current?.setOption(option as unknown as EChartsCoreOption)
  }, [chart])

  const n = chart.points.length
  const meta = n > 0
    ? `${String(chart.points[0][0])} – ${String(chart.points[n - 1][0])}`
    : ''
  return (
    <div className="rounded-lg border border-slate-800 bg-slate-900/60 p-2">
      <p className="mb-1 flex items-baseline gap-1.5 px-0.5 text-[10px] text-slate-500">
        <span className="font-medium text-slate-400">{chart.name || chart.symbol}</span>
        <span className="font-mono">{chart.symbol}</span>
        <span className="ml-auto">{chart.kind === 'daily_kline' ? '日K' : '分时'} · {meta}</span>
      </p>
      <div ref={ref} className="h-[190px] w-full" />
    </div>
  )
}
