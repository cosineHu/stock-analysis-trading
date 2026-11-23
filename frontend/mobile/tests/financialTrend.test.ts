// 财务趋势（单季还原）纯逻辑的 node:test 锁定（M116）。
// 每条对应一个「看起来对但其实在编数」的坑：
//  - 累计值直接排曲线 → 呈现假的「季度骤降」（累计单调增，斜率骗人）；
//  - 基期缺失时用 0 或跨年同期顶替 → 编数；
//  - 非季末日期（如 2026-08-30）当成季度 → 假期次；
//  - 同 (财年,季) 修订行取平均或累加 → 双重计数。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { parsePeriod, toQuarterly, latestQuarters, toYi } from '../src/lib/financialTrend.ts'

test('parsePeriod 只认季末月份，其余 null', () => {
  assert.deepEqual(parsePeriod('2026-03-31'), { year: 2026, quarter: 1 })
  assert.deepEqual(parsePeriod('2026-06-30'), { year: 2026, quarter: 2 })
  assert.deepEqual(parsePeriod('2026-09-30'), { year: 2026, quarter: 3 })
  assert.deepEqual(parsePeriod('2026-12-31'), { year: 2026, quarter: 4 })
  assert.equal(parsePeriod('2026-08-30'), null)
  assert.equal(parsePeriod(''), null)
  assert.equal(parsePeriod(null), null)
})

test('单季还原：Q1=累计，Q2=H1−Q1，Q3=9M−H1，Q4=年报−9M', () => {
  const rows = [
    { period_end: '2026-03-31', revenue: 100, net_income: 20 },
    { period_end: '2026-06-30', revenue: 260, net_income: 55 },
    { period_end: '2026-09-30', revenue: 450, net_income: 90 },
    { period_end: '2026-12-31', revenue: 700, net_income: 150 },
  ]
  const q = toQuarterly(rows)
  assert.deepEqual(q.map(p => p.label), ['2026Q1', '2026Q2', '2026Q3', '2026Q4'])
  assert.deepEqual(q.map(p => p.quarterRevenue), [100, 160, 190, 250])
  assert.deepEqual(q.map(p => p.quarterNetIncome), [20, 35, 35, 60])
})

test('基期缺失 → 单季为 null（不拿 0 或跨年同期顶替）', () => {
  const rows = [
    { period_end: '2025-09-30', revenue: 400, net_income: 80 },
    { period_end: '2026-06-30', revenue: 260, net_income: 55 }, // 缺 2026Q1
    { period_end: '2026-09-30', revenue: 450, net_income: 90 },
  ]
  const q = toQuarterly(rows)
  const q2 = q.find(p => p.label === '2026Q2')!
  assert.equal(q2.quarterRevenue, null, 'Q2 缺 Q1 基期 → null，不得减跨年 Q3')
  assert.equal(q2.quarterNetIncome, null)
  const q3 = q.find(p => p.label === '2026Q3')!
  assert.equal(q3.quarterRevenue, 190, 'Q3 基期（2026Q2 累计）在位 → 正常差分')
})

test('本期累计为 null → 单季 null（不把缺失当 0）', () => {
  const q = toQuarterly([
    { period_end: '2026-03-31', revenue: 100, net_income: 20 },
    { period_end: '2026-06-30', revenue: null, net_income: 55 },
  ])
  const q2 = q.find(p => p.label === '2026Q2')!
  assert.equal(q2.quarterRevenue, null)
  assert.equal(q2.quarterNetIncome, 35)
})

test('同 (财年,季) 修订行只取首个，不累加/不平均', () => {
  const q = toQuarterly([
    { period_end: '2026-03-31', revenue: 100, net_income: 20 },
    { period_end: '2026-03-31', revenue: 999, net_income: 999 },
  ])
  assert.equal(q.length, 1)
  assert.equal(q[0].quarterRevenue, 100)
})

test('字符串数值可解析（parquet 透传可能给字符串）', () => {
  const q = toQuarterly([{ period_end: '2026-03-31', revenue: '100.5', net_income: '20.25' }])
  assert.equal(q[0].quarterRevenue, 100.5)
  assert.equal(q[0].quarterNetIncome, 20.25)
})

test('latestQuarters 取末尾 n 期且升序', () => {
  const rows = [
    { period_end: '2025-03-31', revenue: 10, net_income: 1 },
    { period_end: '2025-06-30', revenue: 25, net_income: 3 },
    { period_end: '2025-09-30', revenue: 45, net_income: 6 },
    { period_end: '2025-12-31', revenue: 70, net_income: 10 },
  ]
  const q = latestQuarters(rows, 3)
  assert.deepEqual(q.map(p => p.label), ['2025Q2', '2025Q3', '2025Q4'])
  assert.equal(q[q.length - 1].label, '2025Q4', '末尾为最新')
})

test('toYi 元→亿元；null 透传不补 0', () => {
  assert.equal(toYi(130970743649.04)!.toFixed(2), '1309.71')
  assert.equal(toYi(null), null)
  assert.equal(toYi(undefined), null)
  assert.equal(toYi(Number.NaN), null)
})

test('fmtSignedYi 正数冠 +、负数自带 -、0 不冠号、null 透传', async () => {
  const { fmtSignedYi } = await import('../src/lib/financialTrend.ts')
  assert.equal(fmtSignedYi(84058979832.29), '+840.6 亿')
  assert.equal(fmtSignedYi(-40316159517.78), '-403.2 亿')
  assert.equal(fmtSignedYi(0), '0.0 亿')
  assert.equal(fmtSignedYi(null), '—')
  assert.equal(fmtSignedYi(undefined), '—')
})

test('fmtIndicatorValue 收敛两位小数；不可解析原样返回；null → —', async () => {
  const { fmtIndicatorValue } = await import('../src/lib/financialTrend.ts')
  assert.equal(fmtIndicatorValue('1.95948900'), '1.96')
  assert.equal(fmtIndicatorValue('4.7625'), '4.76')
  assert.equal(fmtIndicatorValue('713.4505'), '713.45')
  assert.equal(fmtIndicatorValue(0), '0.00')
  assert.equal(fmtIndicatorValue('n/a'), 'n/a', '不可解析不得变成 NaN/null')
  assert.equal(fmtIndicatorValue(null), '—')
  assert.equal(fmtIndicatorValue(undefined), '—')
})
