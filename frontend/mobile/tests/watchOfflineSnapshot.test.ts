import test from 'node:test'
import assert from 'node:assert/strict'
import {
  WATCH_SNAPSHOT_TTL_MS, WatchServerScope, fetchWithWatchSnapshot, isEntriesPayload,
  isQuotesPayload, isWatchSnapshotCurrent, readWatchSnapshot, watchSnapshotKey, writeWatchSnapshot,
} from '../src/lib/watchOfflineSnapshot.ts'

class MemoryStorage {
  values = new Map<string, string>()
  getItem(key: string) { return this.values.get(key) ?? null }
  setItem(key: string, value: string) { this.values.set(key, value) }
  removeItem(key: string) { this.values.delete(key) }
}
const entries = { symbols: [{ symbol: '600000.SH', added_at: null, note: '', name: null, group_ids: [] }] }
const validateEntries = isEntriesPayload
const key = watchSnapshotKey('https://api.example:8443', '42:alice', 'entries')!

test('server generations change even when switching back to a previously visited server', () => {
  const scope = new WatchServerScope()
  const first = scope.enter('https://api.example')
  assert.equal(scope.enter('https://api.example'), first)
  const other = scope.enter('https://other.example')
  assert.notEqual(other, first)
  assert.notEqual(scope.enter('https://api.example'), first)
})

test('in-memory snapshots expire at the same boundary as persisted snapshots', () => {
  const snapshot = { value: entries, savedAt: 1000 }
  assert.equal(isWatchSnapshotCurrent(snapshot, 1000), true)
  assert.equal(isWatchSnapshotCurrent(snapshot, 1000 + WATCH_SNAPSHOT_TTL_MS - 1), true)
  assert.equal(isWatchSnapshotCurrent(snapshot, 1000 + WATCH_SNAPSHOT_TTL_MS), false)
  assert.equal(isWatchSnapshotCurrent(snapshot, 999), false)
  assert.equal(isWatchSnapshotCurrent(undefined, 1000), false)
})

test('late success after an owner change cannot write or return a snapshot', async () => {
  const storage = new MemoryStorage()
  let current = true
  let resolve!: (value: typeof entries) => void
  const live = new Promise<typeof entries>(done => { resolve = done })
  const result = fetchWithWatchSnapshot({ storage, key, fetchLive: () => live,
    validate: validateEntries, isCurrentOwner: () => current })
  current = false
  resolve(entries)
  await assert.rejects(result, /用户或服务器已变更/)
  assert.equal(storage.getItem(key), null)
})

test('snapshots isolate distinct users and server realms, including a server switch back', () => {
  const a = watchSnapshotKey('https://api.example:8443', '42:alice', 'entries')
  const b = watchSnapshotKey('https://api.example:8443', '43:bob', 'entries')
  const otherServer = watchSnapshotKey('https://api.example:9443', '42:alice', 'entries')
  const switchedBack = watchSnapshotKey('https://api.example:8443', '42:alice', 'entries')
  assert.notEqual(a, b)
  assert.notEqual(a, otherServer)
  assert.equal(switchedBack, a)
  const storage = new MemoryStorage()
  writeWatchSnapshot(storage, a, entries, validateEntries, 1000)
  assert.equal(readWatchSnapshot(storage, b, validateEntries, 1001), null)
  assert.equal(readWatchSnapshot(storage, otherServer, validateEntries, 1001), null)
  assert.deepEqual(readWatchSnapshot(storage, switchedBack, validateEntries, 1001)?.value, entries)
})

test('corrupt, malformed, oversized, and expired snapshots are rejected and expired data is removed', () => {
  const storage = new MemoryStorage()
  storage.setItem(key, '{broken json')
  assert.equal(readWatchSnapshot(storage, key, validateEntries, 1001), null)
  assert.equal(storage.getItem(key), null)
  storage.setItem(key, JSON.stringify({ value: { symbols: [{ symbol: 5 }] }, savedAt: 1000 }))
  assert.equal(readWatchSnapshot(storage, key, validateEntries, 1001), null)
  storage.setItem(key, JSON.stringify({ value: entries, savedAt: 1000 }))
  assert.equal(readWatchSnapshot(storage, key, validateEntries, 1000 + WATCH_SNAPSHOT_TTL_MS), null)
  assert.equal(storage.getItem(key), null)
  storage.setItem(key, 'x'.repeat(600 * 1024))
  assert.equal(readWatchSnapshot(storage, key, validateEntries, 1001), null)
  assert.equal(storage.getItem(key), null)
})

test('401/403, HTTP server errors, business errors, invalid owner and no cache never fall back', async () => {
  const storage = new MemoryStorage()
  writeWatchSnapshot(storage, key, entries, validateEntries, 10_000)
  for (const failure of [
    Object.assign(new Error('unauthorized'), { status: 401 }),
    Object.assign(new Error('forbidden'), { status: 403 }),
    Object.assign(new Error('server failure'), { status: 503 }),
    Object.assign(new Error('business rejected'), { code: 'WATCH-400' }),
  ]) {
    await assert.rejects(fetchWithWatchSnapshot({ storage, key, fetchLive: async () => { throw failure }, validate: validateEntries, now: () => 10_001 }))
  }
  await assert.rejects(fetchWithWatchSnapshot({ storage, key: null, fetchLive: async () => { throw new TypeError('offline') }, validate: validateEntries, now: () => 10_001 }))
  await assert.rejects(fetchWithWatchSnapshot({ storage, key, fetchLive: async () => { throw new TypeError('offline') }, validate: validateEntries, now: () => 10_001, isCurrentOwner: () => false }))
  const empty = new MemoryStorage()
  await assert.rejects(fetchWithWatchSnapshot({ storage: empty, key, fetchLive: async () => { throw new TypeError('offline') }, validate: validateEntries }))
})

test('a successful online fetch refreshes snapshot time and content', async () => {
  const storage = new MemoryStorage()
  const result = await fetchWithWatchSnapshot({
    storage, key, fetchLive: async () => ({ symbols: [{ ...entries.symbols[0], note: 'new' }] }),
    validate: validateEntries, now: () => 20_000,
  })
  assert.equal(result.offline, false)
  assert.equal(result.savedAt, 20_000)
  assert.equal(readWatchSnapshot(storage, key, validateEntries, 20_001)?.value.symbols[0]?.note, 'new')
})

test('only network TypeError can serve a quote snapshot and quote schema rejects malformed values', async () => {
  const storage = new MemoryStorage()
  const q = { quotes: [{ symbol: '600000.SH', name: null, price: null, pct: null, close: null, change_pct: null }] }
  assert.equal(isQuotesPayload(q), true)
  assert.equal(isQuotesPayload({ quotes: [{ symbol: 'x', price: '12' }] }), false)
  const quoteKey = watchSnapshotKey('https://api.example', '42:alice', 'quotes')!
  writeWatchSnapshot(storage, quoteKey, q, isQuotesPayload, 30_000)
  const fallback = await fetchWithWatchSnapshot({ storage, key: quoteKey, fetchLive: async () => { throw new TypeError('Failed to fetch') }, validate: isQuotesPayload, now: () => 30_001 })
  assert.equal(fallback.offline, true)
  assert.equal(fallback.savedAt, 30_000)
})
