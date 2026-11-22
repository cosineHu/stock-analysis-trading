import test from 'node:test'
import assert from 'node:assert/strict'

import { buildIndexMinuteOption, minuteLabel } from '../src/lib/indexMinute.ts'

// M71 大盘分时 option 构建锁（投资科学「上证指数分时」形态）：分钟标签截取、
// close 缺失跳点、昨收基准线只在 pre_close 有值时出现、空行如实 null。

test('minuteLabel：取 HH:mm 段；形态异常原样返回', () => {
  assert.equal(minuteLabel('2026-11-20 09:31'), '09:31')
  assert.equal(minuteLabel('2026-11-20 15:00'), '15:00')
  assert.equal(minuteLabel('09:31'), '09:31')
})

test('buildIndexMinuteOption：收价线逐点、close 缺失跳点', () => {
  const opt = buildIndexMinuteOption(
    [
      { datetime: '2026-11-20 09:31', close: 3532.08 },
      { datetime: '2026-11-20 09:32', close: null },
      { datetime: '2026-11-20 09:33', close: 3533.5 },
    ],
    3587.83,
  )
  assert.ok(opt)
  const series = (opt as { series: Record<string, unknown>[] }).series[0]
  assert.deepEqual(series.data, [3532.08, 3533.5])
  const xAxis = (opt as { xAxis: { data: string[] } }).xAxis
  assert.deepEqual(xAxis.data, ['09:31', '09:33'])
})

test('buildIndexMinuteOption：pre_close 有值 → 昨收虚线 + y 轴边界并入昨收', () => {
  const withPre = buildIndexMinuteOption(
    [{ datetime: '2026-11-20 09:31', close: 100 }],
    110,
  )
  const series1 = (withPre as { series: Record<string, unknown>[] }).series[0]
  assert.ok(series1.markLine)
  // 昨收 110 > 数据 max 100 → y 轴 max 函数并入昨收（基准线在可视范围内）
  const yAxis1 = (withPre as { yAxis: Record<string, unknown> }).yAxis
  assert.equal(
    (yAxis1.max as (v: { max: number }) => number)({ max: 100 }),
    110,
  )
  const noPre = buildIndexMinuteOption([{ datetime: '2026-11-20 09:31', close: 1 }], null)
  const series2 = (noPre as { series: Record<string, unknown>[] }).series[0]
  assert.equal(series2.markLine, undefined)
  const yAxis2 = (noPre as { yAxis: Record<string, unknown> }).yAxis
  assert.equal(yAxis2.min, undefined)
  const nanPre = buildIndexMinuteOption([{ datetime: '2026-11-20 09:31', close: 1 }], Number.NaN)
  const series3 = (nanPre as { series: Record<string, unknown>[] }).series[0]
  assert.equal(series3.markLine, undefined)
})

test('buildIndexMinuteOption：空行/全缺 close → null（不渲染不造形）', () => {
  assert.equal(buildIndexMinuteOption([], 1), null)
  assert.equal(buildIndexMinuteOption([{ datetime: '2026-11-20 09:31', close: null }], 1), null)
})
