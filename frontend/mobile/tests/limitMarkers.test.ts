import test from 'node:test'
import assert from 'node:assert/strict'

import { buildLimitMarkers, isRecoveredLimitDown } from '../src/lib/limitMarkers.ts'

// M55 移动端日 K 涨跌停标注（板/炸/跌/翘）——M53 后端列在移动端的呈现面。
// 口径镜像桌面 vendor StockDailyKChart.buildLimitMarkers（同一优先级与同一判定价
// 几何），本文件逐条锁语义：优先级、连板数标签、翘板的前复权几何判定与
// 旧信号回退、缺列/非有限值不臆造。

test('涨停单板标「板」且在上方，黄色（vendor 同色）', () => {
  const markers = buildLimitMarkers([
    { date: '2026-11-19', signal_limit_up: true, consecutive_limit_ups: 1 },
  ])
  assert.equal(markers.length, 1)
  assert.deepEqual(markers[0], {
    date: '2026-11-19',
    text: '板',
    position: 'aboveBar',
    color: '#FACC15',
    event: 'limit_up',
  })
})

test('连板数 >1 直接标板数', () => {
  const markers = buildLimitMarkers([
    { date: '2026-11-19', signal_limit_up: true, consecutive_limit_ups: 3 },
  ])
  assert.equal(markers[0]?.text, '3')
})

test('炸板优先于涨停（同一行两者都真时只出炸）', () => {
  const markers = buildLimitMarkers([
    {
      date: '2026-11-19',
      signal_limit_up: true,
      signal_broken_limit_up: true,
      consecutive_limit_ups: 2,
    },
  ])
  assert.equal(markers.length, 1)
  assert.equal(markers[0]?.event, 'broken_limit_up')
  assert.equal(markers[0]?.text, '炸')
  assert.equal(markers[0]?.position, 'aboveBar')
})

test('跌停标「跌」且在下方，青色', () => {
  const markers = buildLimitMarkers([
    { date: '2026-11-19', signal_limit_down: true, signal_limit_up: false },
  ])
  assert.deepEqual(markers[0], {
    date: '2026-11-19',
    text: '跌',
    position: 'belowBar',
    color: '#22D3EE',
    event: 'limit_down',
  })
})

test('翘板用判定价几何判定：阴线也标（旧信号列 false 仍出翘）', () => {
  // raw_low 跌穿跌停判定价 9.095、raw_close 已回升到其上方 → 盘中翘板（阴阳都算）
  const row = {
    date: '2026-11-19',
    signal_limit_down_recovery: false,
    raw_low: 9.08,
    raw_close: 9.5,
    limit_down_price: 9.095,
  }
  assert.equal(isRecoveredLimitDown(row), true)
  const markers = buildLimitMarkers([row])
  assert.equal(markers.length, 1)
  assert.equal(markers[0]?.event, 'limit_down_recovery')
  assert.equal(markers[0]?.text, '翘')
  assert.equal(markers[0]?.position, 'belowBar')
})

test('判定价缺列（键缺）时回退旧信号列', () => {
  assert.equal(
    isRecoveredLimitDown({ date: '2026-11-19', signal_limit_down_recovery: true }),
    true,
  )
  assert.equal(
    isRecoveredLimitDown({ date: '2026-11-19', signal_limit_down_recovery: false }),
    false,
  )
})

test('判定价非有限或不正 → 不判翘（不臆造）', () => {
  assert.equal(
    isRecoveredLimitDown({
      date: '2026-11-19',
      raw_low: 0,
      raw_close: 9.5,
      limit_down_price: 9.095,
    }),
    false,
  )
  assert.equal(
    isRecoveredLimitDown({
      date: '2026-11-19',
      raw_low: 9.08,
      raw_close: Number.NaN,
      limit_down_price: 9.095,
    }),
    false,
  )
  // 收盘没回到判定价之上（仍封死）→ 不是翘板
  assert.equal(
    isRecoveredLimitDown({
      date: '2026-11-19',
      raw_low: 9.095,
      raw_close: 9.095,
      limit_down_price: 9.095,
    }),
    false,
  )
})

test('无信号行不出标注；缺 date 行跳过（不造坐标）', () => {
  assert.deepEqual(buildLimitMarkers([{ date: '2026-11-19' }]), [])
  assert.deepEqual(
    buildLimitMarkers([
      { date: '', signal_limit_up: true, consecutive_limit_ups: 1 },
      { signal_limit_up: true, consecutive_limit_ups: 1 },
    ]),
    [],
  )
})

test('信号 null/undefined 视为未命中（后端键缺不补 false）', () => {
  assert.deepEqual(
    buildLimitMarkers([
      { date: '2026-11-19', signal_limit_up: null, signal_broken_limit_up: null },
    ]),
    [],
  )
})

test('多行按原序逐行出标注（一行一条，不丢失不合并）', () => {
  const markers = buildLimitMarkers([
    { date: '2026-11-17', signal_limit_up: true, consecutive_limit_ups: 1 },
    { date: '2026-11-18', signal_broken_limit_up: true },
    { date: '2026-11-19', signal_limit_up: true, consecutive_limit_ups: 2 },
  ])
  assert.deepEqual(
    markers.map(m => [m.date, m.text]),
    [
      ['2026-11-17', '板'],
      ['2026-11-18', '炸'],
      ['2026-11-19', '2'],
    ],
  )
})

test('date 带时间后缀时截前 10 位（后端日线为纯日期，防御）', () => {
  const markers = buildLimitMarkers([
    { date: '2026-11-19T00:00:00', signal_limit_up: true, consecutive_limit_ups: 1 },
  ])
  assert.equal(markers[0]?.date, '2026-11-19')
})

test('连板数缺列时按单板兜底（signal_limit_up 为真即至少一板）', () => {
  const markers = buildLimitMarkers([{ date: '2026-11-19', signal_limit_up: true }])
  assert.equal(markers[0]?.text, '板')
})

test('连板数为 0 但 signal_limit_up 为真 → 仍标「板」（不显示 0）', () => {
  const markers = buildLimitMarkers([
    { date: '2026-11-19', signal_limit_up: true, consecutive_limit_ups: 0 },
  ])
  assert.equal(markers[0]?.text, '板')
})