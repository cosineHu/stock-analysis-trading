// 模拟盘回合纯逻辑的 node:test 锁定（M110）。
// 每条都对应一个「看起来对但其实在编数」的坑：
//  - 正序不反转 → 用户以为看的是最近一笔；
//  - null 显示 0 → 后端明说「无亏损回合时盈亏比不可定」；
//  - 回撤符号 → 回撤是负数语义，正数冠 '-'，0 不冠（否则显示「-0%」）。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { fmtDrawdown, fmtRatio, hasRoundStats, newestFirst } from '../src/lib/paperRounds.ts'

test('newestFirst 反转且不改原数组', () => {
  const src = [{ n: 1 }, { n: 2 }, { n: 3 }]
  const out = newestFirst(src)
  assert.deepEqual(out.map(r => r.n), [3, 2, 1])
  assert.deepEqual(src.map(r => r.n), [1, 2, 3], '原数组不得被 reverse 就地修改')
})

test('newestFirst 空/缺失 → 空数组（不抛）', () => {
  assert.deepEqual(newestFirst(null), [])
  assert.deepEqual(newestFirst(undefined), [])
  assert.deepEqual(newestFirst([]), [])
})

test('fmtRatio：null/非有限 → 破折号，不补 0', () => {
  assert.equal(fmtRatio(null), '—')
  assert.equal(fmtRatio(undefined), '—')
  assert.equal(fmtRatio(Number.NaN), '—')
  assert.equal(fmtRatio(0), '0.00', '真 0 是合法值，不能与 null 混同')
  assert.equal(fmtRatio(1.456), '1.46')
})

test('fmtDrawdown：正数冠负号，0 不冠', () => {
  assert.equal(fmtDrawdown(null), '—')
  assert.equal(fmtDrawdown(0), '0%')
  assert.equal(fmtDrawdown(3.456), '-3.46%')
})

test('hasRoundStats：0 回合不渲染统计条', () => {
  assert.equal(hasRoundStats(null), false)
  assert.equal(hasRoundStats({ rounds: 0 }), false)
  assert.equal(hasRoundStats({ rounds: 3 }), true)
})