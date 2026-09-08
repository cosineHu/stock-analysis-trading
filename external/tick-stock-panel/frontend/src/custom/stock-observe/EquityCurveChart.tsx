import { useMemo } from 'react'
import type { EChartsOption } from 'echarts'
import { useECharts } from '@/pages/backtest/charts/useECharts'
import { useChartTheme } from '@/lib/theme'
import type { TrackEquityPoint } from './api'

interface Props {
  points: TrackEquityPoint[]
}

/** 轴侧资金缩写（万/亿），与上游 StrategyNavChart 同口径 */
function axisMoneyFmt(v: number): string {
  if (Math.abs(v) >= 100_000_000) return `${(v / 100_000_000).toFixed(1)}亿`
  if (Math.abs(v) >= 10_000) return `${(v / 10_000).toFixed(0)}万`
  return v.toFixed(0)
}

/** 模拟净值曲线（单网格：净值面积线 + dataZoom；主题色取 useChartTheme）。 */
export function EquityCurveChart({ points }: Props) {
  const ct = useChartTheme()
  const option = useMemo<EChartsOption>(() => {
    const dates = points.map(p => p.date)
    const values = points.map(p => p.value)
    const moneyFmt = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 0 })
    const navColor = '#3b82f6'

    return {
      animation: false,
      grid: { left: 64, right: 16, top: 20, bottom: 44 },
      xAxis: {
        type: 'category',
        data: dates,
        axisLabel: { color: ct.text, fontSize: 10, interval: Math.max(0, Math.floor(dates.length / 8)) },
        axisTick: { show: false },
        axisLine: { lineStyle: { color: ct.border } },
      },
      yAxis: {
        type: 'value',
        scale: true,
        name: '模拟净值',
        nameTextStyle: { color: ct.text, fontSize: 10, padding: [0, 0, 4, 0] },
        axisLabel: { color: ct.text, fontSize: 10, formatter: axisMoneyFmt },
        splitLine: { lineStyle: { color: ct.grid } },
        axisLine: { show: false },
      },
      dataZoom: [
        { type: 'inside', zoomOnMouseWheel: true, moveOnMouseMove: true, moveOnMouseWheel: false },
        {
          type: 'slider',
          height: 16,
          bottom: 8,
          borderColor: ct.border,
          backgroundColor: ct.zoomFill,
          fillerColor: 'rgba(59,130,246,0.18)',
          handleStyle: { color: ct.text, borderColor: '#94a3b8' },
          textStyle: { color: ct.text, fontSize: 10 },
          brushSelect: false,
        },
      ],
      tooltip: {
        trigger: 'axis',
        backgroundColor: ct.tooltipBg,
        borderColor: ct.tooltipBorder,
        textStyle: { color: ct.tooltipText, fontSize: 12 },
        formatter: (params: unknown) => {
          const list = Array.isArray(params) ? params : []
          const first = list[0] as { axisValue?: string; value?: number } | undefined
          if (!first) return ''
          // 区间收益 = 相对区间首点
          const base = values[0]
          const ret = base != null && first.value != null && base !== 0
            ? ((first.value - base) / base) * 100
            : null
          let html = `<div style="font-size:11px;color:${ct.text};margin-bottom:4px">${first.axisValue ?? ''}</div>`
          html += `<div style="display:flex;justify-content:space-between;gap:16px">
            <span style="color:${navColor}">净值</span>
            <span style="font-family:monospace">${moneyFmt.format(first.value ?? 0)}</span>
          </div>`
          if (ret != null) {
            const color = ret > 0 ? '#ef4444' : ret < 0 ? '#10b981' : ct.text
            html += `<div style="display:flex;justify-content:space-between;gap:16px">
              <span style="color:${ct.text}">区间收益</span>
              <span style="font-family:monospace;color:${color}">${ret >= 0 ? '+' : ''}${ret.toFixed(2)}%</span>
            </div>`
          }
          return html
        },
      },
      series: [
        {
          name: '净值',
          type: 'line',
          data: values,
          symbol: points.length > 120 ? 'none' : 'circle',
          symbolSize: 4,
          itemStyle: { color: navColor },
          lineStyle: { color: navColor, width: 2 },
          areaStyle: {
            color: {
              type: 'linear', x: 0, y: 0, x2: 0, y2: 1,
              colorStops: [
                { offset: 0, color: 'rgba(59,130,246,0.15)' },
                { offset: 1, color: 'rgba(59,130,246,0.01)' },
              ],
            },
          },
        },
      ],
    }
  }, [points, ct])

  const chartRef = useECharts(option, [points, ct])

  return (
    <div>
      <div className="px-3 pb-1 text-right text-[10px] text-muted">滚轮缩放 · 拖动平移</div>
      <div ref={chartRef} className="h-[300px]" />
    </div>
  )
}
