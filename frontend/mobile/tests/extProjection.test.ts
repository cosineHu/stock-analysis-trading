import test from 'node:test'
import assert from 'node:assert/strict'

import {
  extProjections,
  extProjectionsForKeys,
  formatExtValue,
  parseDisplayKey,
  specKeys,
} from '../src/lib/extProjection.ts'

// M145 扩展列投影通用解析（后端 ExtColumns 双命名空间的移动端镜像）：
// 请求侧 `configId.fieldName` ↔ 行键 `configId__fieldName`。锁点：只认双下划线、
// spec 解析容错、显式键取值保序、缺值不产出、4 位小数格式化。

test('parseDisplayKey：只认双下划线，两段皆非空', () => {
  assert.deepEqual(parseDisplayKey('gn_snap__所属概念'), {
    configId: 'gn_snap',
    field: '所属概念',
  })
  // 单下划线不是分隔（config id 自身含下划线）
  assert.equal(parseDisplayKey('gn_snap'), null)
  assert.equal(parseDisplayKey('__x'), null)
  assert.equal(parseDisplayKey('x__'), null)
  assert.equal(parseDisplayKey(''), null)
})

test('specKeys：id.field → configId__field，保序去重', () => {
  assert.deepEqual(
    specKeys('gn_snap.所属概念, flow_ts.净流入,gn_snap.所属概念'),
    ['gn_snap__所属概念', 'flow_ts__净流入'],
  )
  // 半成品段（缺点号/缺字段/空段）静默跳过
  assert.deepEqual(specKeys(' ,gn_snap., .x,justid'), [])
})

test('extProjectionsForKeys：按请求键取值，保序', () => {
  const row = {
    symbol: '600519.SH',
    close: 1500,
    'gn_snap__所属概念': '白酒',
    'flow_ts__净流入': 12.5,
  }
  const items = extProjectionsForKeys(row, ['flow_ts__净流入', 'gn_snap__所属概念'])
  assert.equal(items.length, 2)
  assert.deepEqual(items[0], {
    key: 'flow_ts__净流入',
    label: 'flow_ts · 净流入',
    value: '12.5',
  })
  assert.deepEqual(items[1], {
    key: 'gn_snap__所属概念',
    label: 'gn_snap · 所属概念',
    value: '白酒',
  })
})

test('extProjectionsForKeys：缺值/null/空串/坏键不产出', () => {
  const row = { 'a__x': null, 'b__y': '', 'c__z': 0, bad: 1 }
  const items = extProjectionsForKeys(row, ['a__x', 'b__y', 'c__z', 'bad', 'missing__k'])
  assert.equal(items.length, 1)
  assert.equal(items[0].key, 'c__z')
  assert.equal(items[0].value, '0')
})

test('extProjections：契约键集排除，只认投影键', () => {
  const items = extProjections(
    { symbol: '600519.SH', close: 1500, 'gn_snap__所属概念': '白酒' },
    new Set(['symbol', 'close']),
  )
  assert.deepEqual(items.map(i => i.key), ['gn_snap__所属概念'])
})

test('formatExtValue：数值 4 位小数、非有限数占位、字符串原样', () => {
  assert.equal(formatExtValue(1.23456789), '1.2346')
  assert.equal(formatExtValue(88.5), '88.5')
  assert.equal(formatExtValue(Number.NaN), '—')
  assert.equal(formatExtValue('白酒'), '白酒')
})
