// 助手附图 echarts option 构建器（M57 移动端呈现面）——数据面 = M56 后端
// `tool_result.charts` payload（api-contract 契约；上游 tools.py 同形）。
//
// 纯函数（无 echarts/DOM 依赖，node:test 直测）：组件层只负责 init/setOption。
// 语义：echarts 蜡烛序 [open, close, low, high]（后端 points 是
// [date, open, high, low, close, volume]——此处换算）；A 股红涨绿跌；昨收基准线
// 仅在 prev_close 在位时挂；不足 2 点不渲染（后端已保证 ≥2，双保险不臆造坐标）。
// 点数不二次截断——封顶（120/240）由后端 M56 保证，前端如实渲染。

/** 后端 charts payload 最小投影（api-contract `tool_result.charts`）。 */
export interface AssistantChartPayload {
  kind: 'daily_kline' | 'intraday'
  symbol: string
  name?: string
  /** 日K [date,open,high,low,close,volume]；分时 [HH:mm,close,volume]。 */
  points: (string | number | null)[][]
  prev_close?: number
}

/** 构建器产出的精简 option 形（组件层 cast 到 EChartsCoreOption）。 */
export interface AssistantChartOption {
  grid: Record<string, unknown>[]
  xAxis: Record<string, unknown>[]
  yAxis: Record<string, unknown>[]
  series: Record<string, unknown>[]
  tooltip: Record<string, unknown>
}

const UP = '#ef4444' // A 股语义红涨
const DOWN = '#22c55e' // 绿跌
const AXIS_LABEL = { color: '#94a3b8', fontSize: 9 }
const SPLIT_LINE = { lineStyle: { color: 'rgba(148,163,184,0.08)' } }

function finiteOrNull(v: string | number | null | undefined): number | null {
  if (v == null || v === '') return null // Number(null)=0 的坑：缺列 ≠ 0
  const n = typeof v === 'number' ? v : Number(v)
  return Number.isFinite(n) ? n : null
}

/** 日K option（蜡烛 + 量柱双栅格）；不足 2 点 → null。 */
export function dailyKlineOption(chart: AssistantChartPayload): AssistantChartOption | null {
  if (chart.kind !== 'daily_kline' || chart.points.length < 2) return null
  const dates: string[] = []
  const candles: (number | null)[][] = []
  const volumes: { value: number | null; itemStyle: { color: string } }[] = []
  for (const p of chart.points) {
    const [date, open, high, low, close, volume] = p
    const o = finiteOrNull(open)
    const h = finiteOrNull(high)
    const l = finiteOrNull(low)
    const c = finiteOrNull(close)
    if (date == null || o == null || c == null) continue // 与后端跳行口径一致
    dates.push(String(date))
    candles.push([o, c, l, h])
    const v = finiteOrNull(volume)
    volumes.push({
      value: v, // 缺量 null 保留（不补零，后端同口径）
      itemStyle: { color: c >= o ? UP : DOWN },
    })
  }
  if (dates.length < 2) return null
  return {
    grid: [
      { left: 44, right: 8, top: 6, height: '58%' },
      { left: 44, right: 8, top: '74%', height: '18%' },
    ],
    xAxis: [
      { type: 'category', data: dates, axisLabel: AXIS_LABEL, gridIndex: 0, boundaryGap: true },
      { type: 'category', data: dates, axisLabel: { show: false }, gridIndex: 1, boundaryGap: true },
    ],
    yAxis: [
      { type: 'value', scale: true, axisLabel: AXIS_LABEL, splitLine: SPLIT_LINE, gridIndex: 0 },
      { type: 'value', axisLabel: { show: false }, splitLine: { show: false }, gridIndex: 1 },
    ],
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    series: [
      {
        type: 'candlestick',
        data: candles,
        itemStyle: { color: UP, color0: DOWN, borderColor: UP, borderColor0: DOWN },
        xAxisIndex: 0,
        yAxisIndex: 0,
      },
      { type: 'bar', data: volumes, xAxisIndex: 1, yAxisIndex: 1 },
    ],
  }
}

/** 分时 option（收盘折线 + 面积 + 量柱；prev_close 在位挂昨收基准虚线）。 */
export function intradayOption(chart: AssistantChartPayload): AssistantChartOption | null {
  if (chart.kind !== 'intraday' || chart.points.length < 2) return null
  const times: string[] = []
  const closes: number[] = []
  const volumes: { value: number; itemStyle: { color: string } }[] = []
  for (const p of chart.points) {
    const [time, close, volume] = p
    const c = finiteOrNull(close)
    const v = finiteOrNull(volume)
    if (time == null || c == null) continue
    times.push(String(time))
    closes.push(c)
    volumes.push({ value: v ?? 0, itemStyle: { color: v == null ? 'rgba(148,163,184,0.4)' : UP } })
  }
  if (times.length < 2) return null
  const line: Record<string, unknown> = {
    type: 'line',
    data: closes,
    showSymbol: false,
    lineStyle: { color: UP, width: 1.5 },
    areaStyle: { color: 'rgba(239,68,68,0.10)' },
    xAxisIndex: 0,
    yAxisIndex: 0,
  }
  if (chart.prev_close != null && Number.isFinite(chart.prev_close)) {
    line.markLine = {
      silent: true,
      symbol: 'none',
      lineStyle: { color: '#94a3b8', type: 'dashed', width: 1 },
      label: { show: false },
      data: [{ yAxis: chart.prev_close }],
    }
  }
  return {
    grid: [
      { left: 44, right: 8, top: 6, height: '58%' },
      { left: 44, right: 8, top: '74%', height: '18%' },
    ],
    xAxis: [
      { type: 'category', data: times, axisLabel: AXIS_LABEL, gridIndex: 0, boundaryGap: false },
      { type: 'category', data: times, axisLabel: { show: false }, gridIndex: 1, boundaryGap: false },
    ],
    yAxis: [
      { type: 'value', scale: true, axisLabel: AXIS_LABEL, splitLine: SPLIT_LINE, gridIndex: 0 },
      { type: 'value', axisLabel: { show: false }, splitLine: { show: false }, gridIndex: 1 },
    ],
    tooltip: { trigger: 'axis' },
    series: [line, { type: 'bar', data: volumes, xAxisIndex: 1, yAxisIndex: 1 }],
  }
}