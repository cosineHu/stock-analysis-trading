// 大盘分时图（M71，投资科学 daily-watch「上证指数分时」形态的移动吸收）：
// /api/index/minute（东财 klt=1 最新会话 live）的 echarts option 纯函数层
//（无 fetch/DOM 依赖，node:test 直测）。收价线 + 昨收虚线基准（pre_close
// 缺不画基准线——键缺不造）；分钟行 close 缺失跳点。

export interface IndexMinuteRow {
  datetime: string
  close: number | null
}

/**
 * "2026-11-20 09:31" → "09:31"（分时横轴标签）；形态异常原样返回（不臆造）。
 */
export function minuteLabel(datetime: string): string {
  return datetime.length >= 16 ? datetime.slice(11, 16) : datetime
}

/**
 * 分时 option：收价折线 + 昨收虚线（preClose 缺/非有限数 → 无基准线）。
 * rows 空 → null（不渲染不造形）。
 */
export function buildIndexMinuteOption(
  rows: readonly IndexMinuteRow[],
  preClose: number | null | undefined,
): Record<string, unknown> | null {
  const pts = rows
    .filter(r => r.close != null && Number.isFinite(r.close))
    .map(r => ({ label: minuteLabel(r.datetime), value: r.close as number }))
  if (pts.length === 0) return null
  const series: Record<string, unknown> = {
    type: 'line',
    name: '指数',
    data: pts.map(p => p.value),
    symbol: 'none',
    lineStyle: { color: '#38bdf8', width: 1.4 },
    itemStyle: { color: '#38bdf8' },
  }
  // y 轴边界并入昨收（分时图核心语义 = 当日相对昨收的位置；否则 scale:true
  // 只按数据缩放，昨收虚线在可视范围外形同虚设）
  const yAxis: Record<string, unknown> = {
    type: 'value',
    scale: true,
    axisLabel: { fontSize: 9, color: '#64748b', formatter: (v: number) => v.toFixed(0) },
    splitLine: { lineStyle: { color: '#1e293b' } },
  }
  if (preClose != null && Number.isFinite(preClose)) {
    series.markLine = {
      silent: true,
      symbol: 'none',
      data: [{ yAxis: preClose }],
      lineStyle: { color: 'rgba(148,163,184,0.55)', type: 'dashed', width: 1 },
      label: { show: false },
    }
    yAxis.min = (v: { min: number }) => Math.min(v.min, preClose)
    yAxis.max = (v: { max: number }) => Math.max(v.max, preClose)
  }
  return {
    grid: { left: 44, right: 12, top: 10, bottom: 20 },
    tooltip: {
      trigger: 'axis',
      backgroundColor: '#0f172a',
      borderColor: '#1e293b',
      textStyle: { color: '#e2e8f0', fontSize: 10 },
      valueFormatter: (v: unknown) => (typeof v === 'number' ? v.toFixed(2) : '—'),
    },
    xAxis: {
      type: 'category',
      data: pts.map(p => p.label),
      axisLabel: {
        fontSize: 9,
        color: '#64748b',
        interval: Math.max(0, Math.floor(pts.length / 4)),
      },
      axisLine: { lineStyle: { color: '#334155' } },
      axisTick: { show: false },
      boundaryGap: false,
    },
    yAxis,
    series: [series],
  }
}
