import test from 'node:test'
import assert from 'node:assert/strict'

import { freshnessBadge } from '../src/lib/quoteFreshness.ts'

// M148 报价新鲜度徽标：live/historical 不打扰（正常态），异常态出短标签，
// 未知状态灰「待确认」不猜语义。

test('freshnessBadge：live / historical / 缺自述 → 不出徽标', () => {
  assert.equal(freshnessBadge({ state: 'live', message: '实时行情' }), null)
  assert.equal(freshnessBadge({ state: 'historical', message: '历史行情' }), null)
  assert.equal(freshnessBadge(null), null)
  assert.equal(freshnessBadge(undefined), null)
})

test('freshnessBadge：延迟/过期 → 琥珀', () => {
  const delayed = freshnessBadge({ state: 'delayed', message: '行情更新延迟，保留最近有效数据' })
  assert.deepEqual(delayed, {
    label: '延迟',
    tone: 'warn',
    title: '行情更新延迟，保留最近有效数据',
  })
  assert.equal(freshnessBadge({ state: 'stale', message: '行情已过期' })?.tone, 'warn')
})

test('freshnessBadge：未开启/缺数据 → 灰', () => {
  assert.equal(freshnessBadge({ state: 'disabled', message: '实时行情未开启' })?.label, '实时关')
  assert.equal(freshnessBadge({ state: 'missing', message: '暂无可用行情' })?.tone, 'muted')
  assert.equal(freshnessBadge({ state: 'paused', message: '实时行情暂时暂停' })?.label, '暂停')
})

test('freshnessBadge：未知状态 → 灰「待确认」且 title 带原 message', () => {
  const badge = freshnessBadge({ state: 'legendary', message: '新状态说明' })
  assert.deepEqual(badge, { label: '待确认', tone: 'muted', title: '新状态说明' })
})

test('freshnessBadge：message 缺失时 title 退化为 state 原值', () => {
  const badge = freshnessBadge({ state: 'unknown', message: '' })
  assert.equal(badge?.label, '待确认')
  assert.equal(badge?.title, 'unknown')
})
