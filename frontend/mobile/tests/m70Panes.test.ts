import test from 'node:test'
import assert from 'node:assert/strict'

import {
  buildIndicatorLine,
  buildKdjLines,
  buildMacdHist,
  buildVolumeBars,
} from '../src/lib/klinePanes.ts'
import { buildChipProfile } from '../src/lib/chipDistribution.ts'

// M70 参考站吸收（投资科学多副图 + 筹码图）：副图构建跳缺列不造 0；筹码近似
// 口径的三角分布单调性与获利比例数学。

const ROWS = [
  { date: '2026-11-17', open: 10, close: 11, volume: 1000, macd_dif: 0.1, macd_dea: 0.08, macd_hist: 0.02, kdj_k: 60, kdj_d: 55, kdj_j: 70 },
  { date: '2026-11-18', open: 11, close: 10.5, volume: 800, macd_dif: 0.09, macd_dea: 0.085, macd_hist: -0.01, kdj_k: 50, kdj_d: 52, kdj_j: 46 },
  { date: '2026-11-19', open: 10.5, close: 10.8, volume: null, macd_hist: 0.03, kdj_k: null, kdj_d: 53, kdj_j: 60 },
]

test('buildVolumeBars：涨红跌绿；volume 缺失跳柱', () => {
  const bars = buildVolumeBars(ROWS)
  assert.deepEqual(bars, [
    { time: '2026-11-17', value: 1000, color: '#ef4444' },
    { time: '2026-11-18', value: 800, color: '#22c55e' },
  ])
})

test('buildMacdHist：hist 正红负绿；缺失跳柱', () => {
  assert.deepEqual(buildMacdHist(ROWS), [
    { time: '2026-11-17', value: 0.02, color: '#ef4444' },
    { time: '2026-11-18', value: -0.01, color: '#22c55e' },
    { time: '2026-11-19', value: 0.03, color: '#ef4444' },
  ])
})

test('buildIndicatorLine / buildKdjLines：各线独立跳点（K 缺不影响 D/J）', () => {
  const kdj = buildKdjLines(ROWS)
  assert.deepEqual(kdj.k, [
    { time: '2026-11-17', value: 60 },
    { time: '2026-11-18', value: 50 },
  ])
  assert.equal(kdj.d.length, 3)
  assert.equal(kdj.j.length, 3)
  assert.deepEqual(buildIndicatorLine(ROWS, r => r.macd_dif), [
    { time: '2026-11-17', value: 0.1 },
    { time: '2026-11-18', value: 0.09 },
  ])
})

test('buildChipProfile：单日全在峰位 → 获利比例按现价分界', () => {
  // 10 天单峰筹码：low/high 9..11，close 10（峰在中）；现价 10 → 约 50%
  const rows = Array.from({ length: 12 }, () => ({
    date: '2026-11-19',
    low: 9,
    high: 11,
    close: 10,
    volume: 1000,
  }))
  const p = buildChipProfile(rows, { binsCount: 20, minDays: 10 })
  assert.ok(p)
  assert.equal(p.days, 12)
  // 现价 10 在区间中点 → 获利 ≈ 50%（三角对称）
  assert.ok(Math.abs(p.profitPct - 50) <= 5, `profitPct=${p.profitPct}`)
  // 现价抬到 11 → 全部获利
  const rowsHi = rows.map(r => ({ ...r, close: 11 }))
  const pHi = buildChipProfile(rowsHi, { binsCount: 20, minDays: 10 })
  assert.ok(pHi!.profitPct >= 95, `profitPct=${pHi!.profitPct}`)
  // 现价压到 9 → 获利 ≈ 0
  const rowsLo = rows.map(r => ({ ...r, close: 9 }))
  const pLo = buildChipProfile(rowsLo, { binsCount: 20, minDays: 10 })
  assert.ok(pLo!.profitPct <= 5, `profitPct=${pLo!.profitPct}`)
})

test('buildChipProfile：衰减让老筹码变轻（新量峰更突出）', () => {
  const mk = (close: number) =>
    Array.from({ length: 12 }, () => ({ date: 'd', low: 9, high: 11, close, volume: 1000 }))
  const flat = buildChipProfile(mk(10), { binsCount: 20, minDays: 10 })
  // 尖峰形态：中间档筹码高于两侧
  assert.ok(flat)
  const midChips = flat.bins[Math.floor(flat.bins.length / 2)]?.chips ?? 0
  const edgeChips = flat.bins[1]?.chips ?? 0
  assert.ok(midChips > edgeChips * 1.5)
})

test('buildChipProfile：样本不足/无量/单价位 → null（不造）', () => {
  assert.equal(buildChipProfile([], {}), null)
  assert.equal(
    buildChipProfile(
      Array.from({ length: 5 }, () => ({ date: 'd', low: 9, high: 11, close: 10, volume: 100 })),
      { minDays: 10 },
    ),
    null,
  )
  assert.equal(
    buildChipProfile(Array.from({ length: 12 }, () => ({ date: 'd', low: 9, high: 11, close: 10, volume: 0 })), { minDays: 10 }),
    null,
  )
  // 单价位区间（hi==lo）无法分箱 → null
  assert.equal(
    buildChipProfile(Array.from({ length: 12 }, () => ({ date: 'd', low: 10, high: 10, close: 10, volume: 100 })), { minDays: 10 }),
    null,
  )
})
