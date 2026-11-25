import test from 'node:test'
import assert from 'node:assert/strict'

import { extColumnName } from '../src/lib/extColumns.ts'

// M141 扩展列合成（后端 app/market/executor/ExtColumns 的移动端镜像）——
// 选股条件构建器「扩展列」组下发 DSL 用的列名形态。锁：Unicode 消毒同形
// （中文保留——ASCII \w 口径会把中文整段换下划线=两端漂移）、合成形态一致。

test('extColumnName：特殊字符 → _，中文字段名保留', () => {
  assert.equal(extColumnName('flow_ts', '净流入'), 'ext_flow_ts_净流入')
  assert.equal(extColumnName('my-table', 'net flow'), 'ext_my_table_net_flow')
  assert.equal(extColumnName('north', '北向资金(净)'), 'ext_north_北向资金_净_')
})

test('extColumnName：配置 id 消毒后 DSL 仍与后端反查一致', () => {
  // 后端 VALID_ID 只允许 [a-zA-Z0-9_]，id 本身无需消毒——同名直通
  assert.equal(extColumnName('smoke_north_flow', 'net_inflow'),
    'ext_smoke_north_flow_net_inflow')
})
