// M103 助手确认卡映射测试（node --experimental-strip-types --test）。
// 锁三件：① rounds_confirm 必须产出卡片（此前移动端整支缺失，长任务只能
// 干等 120s 超时）；② 两类卡的按钮文案不同（「继续/停止」vs「批准执行/拒绝」）；
// ③ 非确认事件与缺 call_id 的事件一律不产卡（防误挂）。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { confirmCardOf, confirmButtons, confirmToast } from '../src/lib/assistantConfirm.ts'

test('confirmCardOf：action_confirm → 写操作确认卡', () => {
  const card = confirmCardOf({
    type: 'action_confirm',
    call_id: 'call_1',
    name: 'add_to_watchlist',
    label: '加入自选',
    risk: '将修改你的自选列表',
  })
  assert.deepEqual(card, {
    callId: 'call_1',
    name: 'add_to_watchlist',
    label: '加入自选',
    risk: '将修改你的自选列表',
    kind: 'action',
  })
})

test('confirmCardOf：rounds_confirm → 轮次检查点卡（回归点：此前整支缺失）', () => {
  const card = confirmCardOf({ type: 'rounds_confirm', call_id: 'chk_1', reached: 100 })
  assert.ok(card, 'rounds_confirm 必须产出卡片，否则移动端只能干等超时')
  assert.equal(card.kind, 'rounds')
  assert.equal(card.callId, 'chk_1')
  assert.match(card.label, /100/)
  assert.match(card.risk, /继续/)
  assert.match(card.risk, /停止/)
})

test('confirmCardOf：rounds_confirm 缺 reached 时降级但不崩', () => {
  const card = confirmCardOf({ type: 'rounds_confirm', call_id: 'chk_2' })
  assert.ok(card)
  assert.equal(card.kind, 'rounds')
  assert.ok(card.label.length > 0, '文案不能为空')
})

test('confirmCardOf：非确认事件返回 null', () => {
  for (const type of ['delta', 'tool_call', 'tool_result', 'notice', 'done', 'ping', 'error']) {
    assert.equal(confirmCardOf({ type, call_id: 'x' }), null, `${type} 不该产卡`)
  }
})

test('confirmCardOf：缺 call_id 一律不产卡（否则决策端点无处可打）', () => {
  assert.equal(confirmCardOf({ type: 'action_confirm' }), null)
  assert.equal(confirmCardOf({ type: 'rounds_confirm' }), null)
})

test('confirmButtons：轮次卡不说「批准执行」', () => {
  const rounds = confirmButtons({ callId: 'a', name: '', label: '', risk: '', kind: 'rounds' })
  assert.deepEqual(rounds, { approve: '继续', deny: '停止' })
  const action = confirmButtons({ callId: 'b', name: '', label: '', risk: '', kind: 'action' })
  assert.deepEqual(action, { approve: '批准执行', deny: '拒绝' })
})

test('confirmToast：两类卡提示语不同', () => {
  const rounds = { callId: 'a', name: '', label: '', risk: '', kind: 'rounds' as const }
  const action = { callId: 'b', name: '', label: '', risk: '', kind: 'action' as const }
  assert.equal(confirmToast(rounds, true), '已继续，运行中…')
  assert.equal(confirmToast(rounds, false), '已停止')
  assert.equal(confirmToast(action, true), '已批准，执行中…')
  assert.equal(confirmToast(action, false), '已拒绝')
})
