// M103 会话同步合并测试（node --experimental-strip-types --test）。
//
// 锁住的核心风险：后端 `AssistantSessionStore.save` 是**整体覆盖**语义。
// 移动端若把自己那一条会话直接 PUT，服务端上其他设备的会话会被整批删除。
// 这一层合并是防数据丢失的唯一屏障。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createSerializedSync, findActiveSession, mergeForSync, pickActiveId, MAX_SESSIONS } from '../src/lib/assistantSessions.ts'

const s = (id: string, createdAt: number, n = 1) => ({
  id,
  createdAt,
  messages: Array.from({ length: n }, (_, i) => ({ role: 'user', content: `${id}-${i}` })),
})

test('mergeForSync：不同 id 一律保留（不删别的设备的会话）', () => {
  const remote = [s('phone-a', 100), s('tablet-b', 200)]
  const local = [s('phone-a', 100, 3)]
  const merged = mergeForSync(remote, local)
  const ids = merged.map(x => x.id).sort()
  assert.deepEqual(ids, ['phone-a', 'tablet-b'], 'tablet-b 必须保留')
})

test('mergeForSync：同 id 以本地为准（本地是最新编辑）', () => {
  const remote = [s('x', 100, 1)]
  const local = [s('x', 100, 5)]
  const merged = mergeForSync(remote, local)
  assert.equal(merged.length, 1)
  assert.equal(merged[0].messages.length, 5, '应取本地那份')
})

test('mergeForSync：按 createdAt 倒序', () => {
  const merged = mergeForSync([s('old', 100), s('new', 300)], [s('mid', 200)])
  assert.deepEqual(merged.map(x => x.id), ['new', 'mid', 'old'])
})

test('mergeForSync：超出上限裁最老的', () => {
  const remote = Array.from({ length: 30 }, (_, i) => s(`r${i}`, 1000 + i))
  const merged = mergeForSync(remote, [], 20)
  assert.equal(merged.length, 20)
  assert.equal(merged[0].id, 'r29', '最新的在最前')
  assert.ok(!merged.some(x => x.id === 'r0'), '最老的被裁掉')
})

test('mergeForSync：默认上限与后端一致（20）', () => {
  assert.equal(MAX_SESSIONS, 20)
})

test('mergeForSync：非法条目（缺 id / 空 id）被丢弃', () => {
  const merged = mergeForSync(
    [{ id: '', createdAt: 1, messages: [] }, s('ok', 2)] as never,
    [{ createdAt: 3, messages: [] } as never],
  )
  assert.deepEqual(merged.map(x => x.id), ['ok'])
})

test('mergeForSync：不修改入参', () => {
  const remote = [s('a', 100)]
  const local = [s('b', 200)]
  const remoteCopy = JSON.stringify(remote)
  mergeForSync(remote, local)
  assert.equal(JSON.stringify(remote), remoteCopy)
})

test('pickActiveId：本地有效优先', () => {
  const merged = [s('a', 200), s('b', 100)]
  assert.equal(pickActiveId(merged, 'b', 'a'), 'b')
})

test('pickActiveId：本地失效退远端', () => {
  const merged = [s('a', 200), s('b', 100)]
  assert.equal(pickActiveId(merged, 'gone', 'a'), 'a')
})

test('pickActiveId：都失效退第一条', () => {
  const merged = [s('a', 200)]
  assert.equal(pickActiveId(merged, 'x', 'y'), 'a')
})

test('pickActiveId：全空返回空串（不造 id）', () => {
  assert.equal(pickActiveId([], 'x', 'y'), '')
})

test('findActiveSession：按远端 activeId 恢复，失效才退回首项', () => {
  const sessions = [s('newest', 300), s('active', 200)]
  assert.equal(findActiveSession(sessions, 'active')?.id, 'active')
  assert.equal(findActiveSession(sessions, 'removed')?.id, 'newest')
})

test('createSerializedSync：进行中的更新合并为最新快照并在前次完成后落盘', async () => {
  let releaseFirst!: () => void
  const firstGate = new Promise<void>(resolve => { releaseFirst = resolve })
  const started: string[] = []
  let concurrent = 0
  let maxConcurrent = 0
  const sync = createSerializedSync(async (sessions: { id: string; createdAt: number; messages: unknown[] }[], _activeId) => {
    concurrent++
    maxConcurrent = Math.max(maxConcurrent, concurrent)
    started.push(sessions[0].messages[0] as string)
    if (started.length === 1) await firstGate
    concurrent--
  })
  const snapshot = (content: string) => [{ id: 'phone', createdAt: 1, messages: [content] }]

  const first = sync(snapshot('first'), 'phone')
  const second = sync(snapshot('second'), 'phone')
  const latest = sync(snapshot('latest'), 'phone')
  assert.deepEqual(started, ['first'])
  releaseFirst()
  await Promise.all([first, second, latest])
  assert.deepEqual(started, ['first', 'latest'])
  assert.equal(maxConcurrent, 1)
})
