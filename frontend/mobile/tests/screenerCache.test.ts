import test from 'node:test'
import assert from 'node:assert/strict'

import { crossStrategies, everSymbols, summaryEntries } from '../src/lib/screenerCache.ts'
import type { ScreenerCachedResult, ScreenerCachedSummary } from '../src/api/screener.ts'

// M68 选股今日缓存投影——ScreenerQueryExe 读面前端纯函数锁：total 降序稳定次序、
// 并集计数合并、交叉命中剔除自身、空态如实空数组（ADR-0003）。

test('summaryEntries：total 降序，同数按 key 字典序', () => {
  const summary: ScreenerCachedSummary = {
    as_of: '2026-11-21',
    results: {
      bStrategy: { total: 5, as_of: '2026-11-21' },
      aStrategy: { total: 5, as_of: '2026-11-21' },
      cStrategy: { total: 20, as_of: '2026-11-21' },
    },
    today_ever_counts: { bStrategy: 8, aStrategy: 5, cStrategy: 20 },
    updated_at: '2026-11-21T15:10:00Z',
  }
  assert.deepEqual(
    summaryEntries(summary).map(e => e.strategyKey),
    ['cStrategy', 'aStrategy', 'bStrategy'],
  )
  const b = summaryEntries(summary).find(e => e.strategyKey === 'bStrategy')
  assert.equal(b?.everCount, 8)
  assert.equal(b?.total, 5)
})

test('summaryEntries：today_ever_counts 缺该策略键 → everCount 0（不造）', () => {
  const summary: ScreenerCachedSummary = {
    as_of: null,
    results: { only: { total: 3, as_of: null } },
    today_ever_counts: {},
    updated_at: null,
  }
  assert.deepEqual(summaryEntries(summary), [
    { strategyKey: 'only', total: 3, everCount: 0, asOf: null },
  ])
})

test('summaryEntries：空/缺 results → []（当日无运行如实空态）', () => {
  assert.deepEqual(summaryEntries(null), [])
  assert.deepEqual(summaryEntries(undefined), [])
  assert.deepEqual(summaryEntries({ as_of: null, results: {}, today_ever_counts: {}, updated_at: null }), [])
})

test('everSymbols：字典序 symbol 列表；无缓存日 → []', () => {
  const cached: ScreenerCachedResult = {
    result: null,
    today_ever_rows: { '600519.SH': {} as never, '000001.SZ': {} as never },
    by_symbol: {},
  }
  assert.deepEqual(everSymbols(cached), ['000001.SZ', '600519.SH'])
  assert.deepEqual(everSymbols({ result: null, today_ever_rows: null, by_symbol: {} }), [])
  assert.deepEqual(everSymbols(null), [])
})

test('crossStrategies：剔除当前策略；无其他命中 → 键缺', () => {
  const cached: ScreenerCachedResult = {
    result: null,
    today_ever_rows: null,
    by_symbol: {
      '000001.SZ': ['macd_golden', 'ma_bull'],
      '600519.SH': ['macd_golden'],
    },
  }
  const cross = crossStrategies(cached, 'macd_golden')
  // 000001 还命中 ma_bull；600519 只有自己 → 不出现在映射里
  assert.deepEqual(cross, { '000001.SZ': ['ma_bull'] })
  // strategyKey=null → 全量映射
  assert.deepEqual(Object.keys(crossStrategies(cached, null)).sort(), ['000001.SZ', '600519.SH'])
})
