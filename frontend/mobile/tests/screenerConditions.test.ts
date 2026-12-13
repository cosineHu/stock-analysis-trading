import assert from 'node:assert/strict'
import test from 'node:test'

import { validateScreenerConditions } from '../src/lib/screenerConditions.ts'
import type { ScreenerConditionDraft, ScreenerConditionField } from '../src/lib/screenerConditions.ts'

const fields: ScreenerConditionField[] = [
  { field: 'change_pct', label: '涨跌幅', ratio: true },
  { field: 'close', label: '收盘价', ratio: false },
]
const draft = (field: string, value: string, op = '>='): ScreenerConditionDraft => ({ field, value, op })

test('全部空白/空格条件忽略，firstFilledIndex 表明无条件可供页面提示并聚焦', () => {
  const result = validateScreenerConditions([draft('change_pct', ''), draft('close', '  \t')], fields)
  assert.deepEqual(result.conditions, [])
  assert.deepEqual(result.issues, [])
  assert.equal(result.firstFilledIndex, -1)
})

test('合法零值保留；比例字段百分数转 DSL 比率，AND 条件次序不变', () => {
  const result = validateScreenerConditions([
    draft('change_pct', ' 0 '), draft('close', '0'), draft('close', '12.5', '<'),
  ], fields)
  assert.deepEqual(result.conditions, ['change_pct >= 0', 'close >= 0', 'close < 12.5'])
  assert.deepEqual(result.issues, [])
  assert.equal(result.firstFilledIndex, 0)
})

test('已填空格以外的无效数值、字段、比较符分别给出索引及具体字段标签', () => {
  const result = validateScreenerConditions([
    draft('change_pct', '5'), draft('close', 'abc'), draft('unknown', '1'), draft('close', '2', '=='),
  ], fields)
  assert.deepEqual(result.conditions, ['change_pct >= 0.05'])
  assert.deepEqual(result.issues, [
    { index: 1, label: '收盘价', reason: 'invalid-number' },
    { index: 2, label: '条件 3', reason: 'invalid-field' },
    { index: 3, label: '收盘价', reason: 'invalid-operator' },
  ])
  assert.equal(result.firstFilledIndex, 0)
})

test('有限性检查拒绝 Infinity、NaN 和溢出值；不把空字符串转换为 0', () => {
  const result = validateScreenerConditions([
    draft('close', 'Infinity'), draft('close', 'NaN'), draft('close', '1e999'), draft('close', ''),
  ], fields)
  assert.deepEqual(result.conditions, [])
  assert.deepEqual(result.issues.map(issue => issue.index), [0, 1, 2])
  assert.equal(result.firstFilledIndex, 0)
})
