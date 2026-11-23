import { test } from 'node:test'
import assert from 'node:assert/strict'

import {
  GUARDIAN_STATUSES,
  statusClass,
  summarizeProfiles,
} from '../src/lib/guardianSummary.ts'

// M107 移动端守护只读镜像：状态分布口径锁。
// 红线（ADR-0003 零编造）：未知 status 不得并进任何已知档；缺 items 不得造数。

test('summarizeProfiles：四档逐一计数 + total 一致', () => {
  const s = summarizeProfiles([
    { strategy_id: 'a', status: 'healthy' },
    { strategy_id: 'b', status: 'healthy' },
    { strategy_id: 'c', status: 'watch', alert: true },
    { strategy_id: 'd', status: 'pending' },
    { strategy_id: 'e', status: 'retired' },
  ])
  assert.equal(s.total, 5)
  assert.equal(s.healthy, 2)
  assert.equal(s.watch, 1)
  assert.equal(s.pending, 1)
  assert.equal(s.retired, 1)
  assert.equal(s.unknown, 0)
  assert.equal(s.alerts, 1)
})

test('summarizeProfiles：未知 status 单独计 unknown，不并入已知档', () => {
  const s = summarizeProfiles([
    { status: 'healthy' },
    { status: 'paused' },          // 后端不会产，但契约漂移时如实呈现
    { status: undefined },
    {},                            // 缺 status
  ])
  assert.equal(s.total, 4)
  assert.equal(s.healthy, 1)
  assert.equal(s.unknown, 3)
  assert.equal(s.pending + s.watch + s.retired, 0)
})

test('summarizeProfiles：缺 items / 非数组 → 全 0（不造四档空壳以外的东西）', () => {
  for (const bad of [undefined, null, {}, 'x', 0]) {
    const s = summarizeProfiles(bad)
    assert.deepEqual(s, {
      total: 0, pending: 0, healthy: 0, watch: 0, retired: 0, unknown: 0, alerts: 0,
    })
  }
})

test('summarizeProfiles：非对象条目如实跳过（不崩、不计入 total）', () => {
  const s = summarizeProfiles([null, 7, 'x', { status: 'healthy' }])
  assert.equal(s.total, 1)
  assert.equal(s.healthy, 1)
})

test('summarizeProfiles：alert 只认严格 true（缺省/false/"true" 不算告警）', () => {
  const s = summarizeProfiles([
    { status: 'watch', alert: true },
    { status: 'watch', alert: false },
    { status: 'watch' },
    { status: 'watch', alert: 'true' },
  ])
  assert.equal(s.watch, 4)
  assert.equal(s.alerts, 1)
})

test('GUARDIAN_STATUSES 与后端档案状态机一致（四档，无遗漏）', () => {
  assert.deepEqual([...GUARDIAN_STATUSES], ['pending', 'healthy', 'watch', 'retired'])
})

test('statusClass：四档各有独立色，未知走灰兜底', () => {
  const known = GUARDIAN_STATUSES.map(statusClass)
  assert.equal(new Set(known).size, 4)
  assert.equal(statusClass('paused'), statusClass(undefined))
  assert.match(statusClass('healthy'), /emerald/)
})