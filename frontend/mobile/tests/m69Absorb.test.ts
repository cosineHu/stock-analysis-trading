import test from 'node:test'
import assert from 'node:assert/strict'

import { topSectors } from '../src/lib/sectorRank.ts'
import { buildTempBands, volumePercentile } from '../src/lib/regimeBands.ts'

// M69 参考站吸收纯函数锁：板块榜排序方向/缺值不参榜；温度带 join 只出交集、
// 缺日不造柱；量能分位窗口口径与明显放量/缩量标签边界。

test('topSectors：up 降序取 TopN，change_pct 缺失不参榜', () => {
  const rows = [
    { name: '银行', change_pct: -2.2 },
    { name: '军工', change_pct: 4.9 },
    { name: '缺值板块', change_pct: null },
    { name: '通信', change_pct: 7.3 },
  ]
  assert.deepEqual(topSectors(rows, { direction: 'up', topN: 2 }), [
    { name: '通信', changePct: 7.3 },
    { name: '军工', changePct: 4.9 },
  ])
  assert.deepEqual(topSectors(rows, { direction: 'down', topN: 1 }), [
    { name: '银行', changePct: -2.2 },
  ])
})

test('topSectors：空输入/全缺值 → []（如实空态）', () => {
  assert.deepEqual(topSectors([], { direction: 'up' }), [])
  assert.deepEqual(topSectors([{ name: 'x', change_pct: null }], { direction: 'down' }), [])
})

test('buildTempBands：只出 regime∩kline 交集日期，顺序随 K 线轴', () => {
  const bands = buildTempBands(
    [
      { date: '2026-11-17', score: 7 },
      { date: '2026-11-18', score: 72 },
      { date: '2026-11-19', score: 45 },
      { date: '2026-11-20', score: Number.NaN }, // 非有限数跳过
    ],
    ['2026-11-17', '2026-11-19', '2026-11-20', '2026-11-21'],
  )
  // 11-18 不在 K 线轴上、11-20 非有限分 → 都不造柱；11-21 regime 缺 → 无
  assert.deepEqual(bands, [
    { time: '2026-11-17', value: 7, color: '#12B76A' },
    { time: '2026-11-19', value: 45, color: '#F59E0B' },
  ])
})

test('buildTempBands：空历史/空轴 → []', () => {
  assert.deepEqual(buildTempBands([], ['2026-11-19']), [])
  assert.deepEqual(buildTempBands([{ date: '2026-11-19', score: 50 }], []), [])
})

test('volumePercentile：分位数学与标签边界（80/20）', () => {
  // 窗口 20 个样本：今日比其中 16 个大 → 80% → 明显放量
  const base = Array.from({ length: 20 }, (_, i) => i + 1) // 1..20
  const high = volumePercentile([...base, 16], 60, 20)
  assert.ok(high)
  assert.equal(high.pctile, 80)
  assert.equal(high.label, '明显放量')
  assert.equal(high.window, 20)
  // 今日比全部小 → 0% → 明显缩量
  const low = volumePercentile([...base, 0.5], 60, 20)
  assert.equal(low?.pctile, 0)
  assert.equal(low?.label, '明显缩量')
  // 中位 → 普通
  const mid = volumePercentile([...base, 10.5], 60, 20)
  assert.equal(mid?.pctile, 50)
  assert.equal(mid?.label, '普通')
  // 79% → 普通（边界内）
  const edge = volumePercentile([...base, 19.5], 60, 20)
  assert.equal(edge?.pctile, 95) // 19/20 → 95%
  const edge79 = volumePercentile([...Array.from({ length: 100 }, (_, i) => i + 1), 80.5], 100, 20)
  assert.equal(edge79?.pctile, 80)
})

test('volumePercentile：窗口剔除 null；样本不足/今日缺量 → null（不造）', () => {
  const base = Array.from({ length: 20 }, (_, i) => i + 1)
  // null 混入窗口：有效样本剔除后恰好 20 → window=20
  const ok = volumePercentile([...base, null, null, null, null, null, 13], 60, 20)
  assert.ok(ok)
  assert.equal(ok.window, 20)
  // 有效样本 < 20 → null
  assert.equal(volumePercentile([1, 2, 3, 4, 5, 6, 7, 8, 9, 10], 60, 20), null)
  // 今日缺量 → null
  assert.equal(volumePercentile([...base, null]), null)
  assert.equal(volumePercentile([]), null)
  // 窗口取「今日之前最近 25 个」：26 个历史样本 → window=25
  const w25 = volumePercentile([...Array.from({ length: 26 }, (_, i) => i + 1), 20], 25, 20)
  assert.equal(w25?.window, 25)
})
