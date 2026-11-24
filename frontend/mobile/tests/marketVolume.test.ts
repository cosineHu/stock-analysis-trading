// M134：看盘页量能卡纯逻辑测试（node:test + 原生 TS type-stripping）。
//
// 锁两条真实陷阱（都是「有值但是假的」形态）：
// ① high_vol_ratio 是百分比不是家数——按家数渲染会少两个数量级；
// ② 本部署 turnover_rate 列全空 → avg_turnover/high_turnover 恒 0，
//    必须显示 — 而不是 0.0%/0 家（否则用户读成「极端缩量」）。
import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  turnoverAvailable,
  volRatioTone,
  volumeCells,
} from '../src/lib/marketVolume.ts'

test('high_vol_ratio 按百分比渲染（不是家数）', () => {
  const cells = volumeCells({ vol_ratio: 1.196, high_vol_ratio: 14.82 }, 5545)
  const cell = cells.find(c => c.label === '放量占比')!
  assert.equal(cell.value, '14.8%')
  // 若被当成家数渲染会得到 "15"，与真实比例差两个数量级
  assert.notEqual(cell.value, '15')
})

test('平均量比两位小数 + 分档语义色', () => {
  const cells = volumeCells({ vol_ratio: 1.196 }, 5545)
  const cell = cells.find(c => c.label === '平均量比')!
  assert.equal(cell.value, '1.20')
  assert.equal(cell.tone, 'text-amber-400') // 1.1~1.5 温和放量
})

test('turnoverAvailable：全 0 视为缺列（本部署形态）', () => {
  assert.equal(turnoverAvailable({ avg_turnover: 0, high_turnover: 0 }, 5545), false)
  // 真 0 换手不可能出现在 5000+ 只活跃标的上（停牌已在装配期滤掉）
  const cells = volumeCells({ avg_turnover: 0, high_turnover: 0 }, 5545)
  assert.equal(cells.find(c => c.label === '平均换手')!.value, '—')
  assert.equal(cells.find(c => c.label === '高换手家数')!.value, '—')
  assert.match(cells.find(c => c.label === '平均换手')!.hint, /无数据/)
})

test('turnoverAvailable：有值即渲染（不被缺列判定吞掉）', () => {
  assert.equal(turnoverAvailable({ avg_turnover: 4.4, high_turnover: 2 }, 5), true)
  const cells = volumeCells({ avg_turnover: 4.4, high_turnover: 2 }, 5)
  assert.equal(cells.find(c => c.label === '平均换手')!.value, '4.40%')
  assert.equal(cells.find(c => c.label === '高换手家数')!.value, '2')
})

test('turnoverAvailable：空市场不判定为有数据', () => {
  assert.equal(turnoverAvailable({ avg_turnover: 3, high_turnover: 1 }, 0), false)
})

test('缺键 → —（不补零）', () => {
  const cells = volumeCells({}, 100)
  for (const label of ['平均量比', '放量占比', '平均换手', '高换手家数']) {
    assert.equal(cells.find(c => c.label === label)!.value, '—', label)
  }
})

test('volRatioTone 四档边界', () => {
  assert.equal(volRatioTone(1.5), 'text-red-400')
  assert.equal(volRatioTone(1.49), 'text-amber-400')
  assert.equal(volRatioTone(1.1), 'text-amber-400')
  assert.equal(volRatioTone(1.0), 'text-slate-300')
  assert.equal(volRatioTone(0.89), 'text-emerald-400')
  assert.equal(volRatioTone(null), null)
})

test('NaN/Infinity 不渲染成数字', () => {
  const cells = volumeCells(
    { vol_ratio: Number.NaN, high_vol_ratio: Number.POSITIVE_INFINITY },
    100,
  )
  assert.equal(cells.find(c => c.label === '平均量比')!.value, '—')
  assert.equal(cells.find(c => c.label === '放量占比')!.value, '—')
})
