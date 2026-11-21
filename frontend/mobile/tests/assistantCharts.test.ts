import test from 'node:test'
import assert from 'node:assert/strict'

import { dailyKlineOption, intradayOption } from '../src/lib/assistantCharts.ts'

// M57 移动端助手附图（tool_result.charts 渲染）：echarts option 纯函数构建器。
// 数据面 = M56 后端 payload（api-contract `tool_result.charts` 契约）；本文件锁
// 换算语义——echarts 蜡烛序 [open,close,low,high]（上游 points 是 [date,o,h,l,c,v]）、
// A 股红涨绿跌配色、昨收基准线、不足 2 点不渲染（不臆造坐标）。

const KLINE = {
  kind: 'daily_kline' as const,
  symbol: '600519.SH',
  name: '贵州茅台',
  points: [
    ['2026-11-17', 10.0, 11.0, 9.9, 10.5, 1234.0],
    ['2026-11-18', 10.5, 11.1, 10.2, 9.8, 1567.0],
    ['2026-11-19', 9.8, 10.6, 9.7, 10.4, 987.0],
  ],
}

const MINUTE = {
  kind: 'intraday' as const,
  symbol: '600519.SH',
  name: '贵州茅台',
  points: [
    ['09:31', 1443.0, 100.0],
    ['09:32', 1444.5, 80.0],
    ['09:33', 1442.1, 0.0],
  ],
  prev_close: 1442.66,
}

test('日K：蜡烛序换算 [open,close,low,high] + 日期轴 + 量柱', () => {
  const opt = dailyKlineOption(KLINE)
  assert.ok(opt)
  const candles = opt.series.find(s => s.type === 'candlestick')
  assert.ok(candles)
  // points[1] = [date, open=10.5, high=11.1, low=10.2, close=9.8, vol]
  // echarts 蜡烛序 = [open, close, low, high] = [10.5, 9.8, 10.2, 11.1]
  assert.deepEqual(candles.data[1], [10.5, 9.8, 10.2, 11.1])
  const cats = opt.xAxis[0].data
  assert.deepEqual(cats, ['2026-11-17', '2026-11-18', '2026-11-19'])
  const vols = opt.series.find(s => s.type === 'bar')
  assert.ok(vols)
  assert.deepEqual(vols.data.map((v: { value: number }) => v.value), [1234.0, 1567.0, 987.0])
})

test('日K：A 股红涨绿跌（收≥开红 / 收<开绿）', () => {
  const opt = dailyKlineOption(KLINE)
  const candles = opt.series.find(s => s.type === 'candlestick')
  // 涨：itemStyle.color；跌：color0（echarts 蜡烛语义）
  assert.equal(candles.itemStyle.color, '#ef4444')
  assert.equal(candles.itemStyle.color0, '#22c55e')
  const vols = opt.series.find(s => s.type === 'bar')
  // 第 1 根收 10.5 ≥ 开 10.0 → 红量柱；第 2 根收 9.8 < 开 10.5 → 绿
  assert.equal(vols.data[0].itemStyle.color, '#ef4444')
  assert.equal(vols.data[1].itemStyle.color, '#22c55e')
})

test('日K：量缺列（null）量柱如实缺席不补零', () => {
  const opt = dailyKlineOption({
    ...KLINE,
    points: [
      ['2026-11-17', 10.0, 11.0, 9.9, 10.5, null],
      ['2026-11-18', 10.5, 11.1, 10.2, 10.8, 100.0],
    ],
  })
  const vols = opt?.series.find(s => s.type === 'bar')
  assert.equal(vols?.data[0].value, null)
})

test('日K：不足 2 点 / 空表不渲染', () => {
  assert.equal(dailyKlineOption({ ...KLINE, points: [KLINE.points[0]] }), null)
  assert.equal(dailyKlineOption({ ...KLINE, points: [] }), null)
})

test('分时：收盘折线 + 昨收基准线 + 量柱', () => {
  const opt = intradayOption(MINUTE)
  const line = opt.series.find(s => s.type === 'line')
  assert.ok(line)
  assert.deepEqual(line.data, [1443.0, 1444.5, 1442.1])
  assert.deepEqual(opt.xAxis[0].data, ['09:31', '09:32', '09:33'])
  const mark = line.markLine?.data?.[0]
  assert.ok(mark)
  assert.equal(mark.yAxis, 1442.66)
  const vols = opt.series.find(s => s.type === 'bar')
  assert.ok(vols)
  assert.deepEqual(vols.data.map((v: { value: number }) => v.value), [100.0, 80.0, 0.0])
})

test('分时：无昨收（prev_close 键缺）不挂基准线', () => {
  const opt = intradayOption({ ...MINUTE, prev_close: undefined })
  const line = opt?.series.find(s => s.type === 'line')
  assert.equal(line?.markLine, undefined)
})

test('分时：不足 2 点不渲染；未知 kind 拒绝', () => {
  assert.equal(intradayOption({ ...MINUTE, points: [MINUTE.points[0]] }), null)
  assert.equal(
    intradayOption({ ...MINUTE, kind: 'daily_kline' as never }),
    null,
  )
  assert.equal(
    dailyKlineOption({ ...KLINE, kind: 'intraday' as never }),
    null,
  )
})

test('kind 与 points 数量均按 payload 驱动（日K点数>分时封顶不受影响）', () => {
  // 后端封顶由 M56 保证（120/240），前端不再二次截断——如实渲染全部点
  const big = dailyKlineOption({
    ...KLINE,
    points: Array.from({ length: 130 }, (_, i) => [`d${i}`, 1, 2, 0.5, 1.5, 10]),
  })
  assert.equal(big?.series.find(s => s.type === 'candlestick').data.length, 130)
})
