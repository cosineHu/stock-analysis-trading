import test from 'node:test'
import assert from 'node:assert/strict'

import { extProjections } from '../src/lib/alertExt.ts'

// M144 告警扩展列投影键解析（后端 M143 AlertExe.attachExtColumns 输出键的镜像）：
// 只认 `configId__fieldName`（双下划线）且不在契约键集里；缺值不产出。
// 锁点：双下划线才分隔（config id 自身可含单下划线）、契约键不误吞、值格式化。

const base = {
  ts: 1795600000000,
  source: 'signal',
  type: 'signal',
  message: 'MA金叉触发',
  symbol: '600519.SH',
}

test('extProjections：双下划线投影键 → 标签与值', () => {
  const items = extProjections({
    ...base,
    'concept_snap__所属概念': '白酒',
    'flow_ts__净流入': 12.5,
  })
  assert.equal(items.length, 2)
  assert.deepEqual(items[0], {
    key: 'concept_snap__所属概念',
    label: 'concept_snap · 所属概念',
    value: '白酒',
  })
  assert.deepEqual(items[1], {
    key: 'flow_ts__净流入',
    label: 'flow_ts · 净流入',
    value: '12.5',
  })
})

test('extProjections：单下划线不误判（config id 自身含下划线）', () => {
  const items = extProjections({
    ...base,
    'flow_ts': 'not-a-projection',
    'a_b_c': 'also-not',
  })
  assert.deepEqual(items, [])
})

test('extProjections：契约键永不进投影（即便含下划线）', () => {
  const items = extProjections({
    ...base,
    rule_id: 'r1',
    rule_name: '规则一',
    change_pct: 0.02,
    signals: ['signal_x'],
    severity: 'info',
  })
  assert.deepEqual(items, [])
})

test('extProjections：缺值/null/空串不产出条目', () => {
  const items = extProjections({
    ...base,
    'a__x': null,
    'b__y': undefined,
    'c__z': '',
    'd__w': 0,
  })
  // 0 是有效值（不是缺值）；其余三个跳过
  assert.equal(items.length, 1)
  assert.equal(items[0].key, 'd__w')
  assert.equal(items[0].value, '0')
})

test('extProjections：数值格式化到 4 位小数（后端 round4 同口径）', () => {
  const items = extProjections({
    ...base,
    'f__a': 1.23456789,
    'f__b': 88.5,
  })
  assert.equal(items[0].value, '1.2346')
  assert.equal(items[1].value, '88.5')
})

test('extProjections：空分隔段不产出（__x / x__ 形态）', () => {
  const items = extProjections({
    ...base,
    '__x': 1,
    'x__': 2,
  })
  assert.deepEqual(items, [])
})
