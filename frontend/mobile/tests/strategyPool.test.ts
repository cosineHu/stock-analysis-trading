// 策略池纯投影的 node:test 锁定（M113）。
// 每条对应一个「看起来对但其实在编数」的坑：
//  - 在池数抄 meta 统计 → 池与库存是两个事实（池内归档即移出，meta 还有
//    不在池内的归档记录），合并成「共 N 个」会把两个口径捏成一个数；
//  - 池序被打乱 → 池顺序即扫描顺序，前端重排会让用户误读扫描优先级；
//  - meta 缺记录按 archived=true 兜底 → 给无记录策略编造「已归档」事实。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { poolSummary } from '../src/lib/strategyPool.ts'

test('空快照/缺失 → 全零空行（不抛）', () => {
  for (const snap of [null, undefined, {}, { pool: [], meta: {} }]) {
    const s = poolSummary(snap as never)
    assert.equal(s.inPool, 0)
    assert.equal(s.archived, 0)
    assert.deepEqual(s.rows, [])
    assert.deepEqual(s.groupsInUse, [])
  }
})

test('在池数 = pool.length；归档数只数 meta.archived（含不在池内的）', () => {
  const s = poolSummary({
    pool: ['a', 'b'],
    meta: {
      a: { archived: false },
      b: {},
      gone: { archived: true },   // 已出池的归档记录
    },
  })
  assert.equal(s.inPool, 2)
  assert.equal(s.archived, 1, '归档数来自 meta 库级记录，与池无关')
})

test('meta 缺记录 → 未归档未分组（不编造 archived=true）', () => {
  const s = poolSummary({ pool: ['x'], meta: {} })
  assert.equal(s.archived, 0)
  assert.equal(s.rows[0].group, null)
  assert.equal(s.rows[0].added_at, null)
})

test('池顺序保持；groupsInUse 去重且不计未分组', () => {
  const s = poolSummary({
    pool: ['b', 'a', 'c'],
    meta: {
      a: { group: '动量' },
      b: { group: '动量' },
      c: {},                       // 未分组
    },
  })
  assert.deepEqual(s.rows.map(r => r.id), ['b', 'a', 'c'], '池顺序即扫描顺序，不得重排')
  assert.deepEqual(s.groupsInUse, ['动量'])
})
