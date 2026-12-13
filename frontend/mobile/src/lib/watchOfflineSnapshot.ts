import type { Quote, WatchlistEntry, WatchlistGroup } from '../api/watch'

export const WATCH_SNAPSHOT_TTL_MS = 24 * 60 * 60 * 1000
export const WATCH_SNAPSHOT_MAX_BYTES = 512 * 1024
const PREFIX = 'mobile.watch.snapshot.v1'
const MAX_ROWS = 2000
const MAX_TEXT = 4096

type Row = Record<string, unknown>
const row = (v: unknown): v is Row => v != null && typeof v === 'object' && !Array.isArray(v)
const text = (v: unknown): v is string => typeof v === 'string' && v.length <= MAX_TEXT
const id = (v: unknown): v is string => text(v) && v.trim().length > 0 && v.length <= 256
const nullableText = (v: unknown) => v === null || text(v)
const nullableNumber = (v: unknown) => v === null || (typeof v === 'number' && Number.isFinite(v))
const uniqueRows = (v: unknown, field: string, valid: (v: unknown) => boolean) =>
  Array.isArray(v) && v.length <= MAX_ROWS && v.every(valid) &&
  new Set(v.map(item => (item as Row)[field])).size === v.length

export function isEntriesPayload(value: unknown): value is { symbols: WatchlistEntry[] } {
  return row(value) && uniqueRows(value.symbols, 'symbol', e => row(e) && id(e.symbol) &&
    nullableText(e.added_at) && text(e.note) && nullableText(e.name) &&
    Array.isArray(e.group_ids) && e.group_ids.length <= MAX_ROWS && e.group_ids.every(id) &&
    (e.position_flag === undefined || typeof e.position_flag === 'boolean'))
}
export function isQuotesPayload(value: unknown): value is { quotes: Quote[] } {
  return row(value) && uniqueRows(value.quotes, 'symbol', q => row(q) && id(q.symbol) && nullableText(q.name) &&
    ['price', 'pct', 'close', 'change_pct'].every(k => nullableNumber(q[k])) &&
    (q.quote_freshness == null || (row(q.quote_freshness) && text(q.quote_freshness.state) && text(q.quote_freshness.message))))
}
export function isGroupsPayload(value: unknown): value is { groups: WatchlistGroup[] } {
  return row(value) && uniqueRows(value.groups, 'id', g => row(g) && id(g.id) && id(g.name) && text(g.color) &&
    (g.count === undefined || (typeof g.count === 'number' && Number.isInteger(g.count) && g.count >= 0)) &&
    (g.avg_change_pct === undefined || nullableNumber(g.avg_change_pct)))
}

export class WatchServerScope {
  private server = ''
  private generation = 0
  enter(server: string): number {
    if (server !== this.server) {
      this.server = server
      this.generation += 1
    }
    return this.generation
  }
}

export interface WatchSnapshot<T> { value: T; savedAt: number }

export function isWatchSnapshotCurrent(snapshot: WatchSnapshot<unknown> | undefined, now = Date.now()): boolean {
  return !!snapshot && Number.isFinite(snapshot.savedAt) && snapshot.savedAt > 0 &&
    now >= snapshot.savedAt && now - snapshot.savedAt < WATCH_SNAPSHOT_TTL_MS
}
export interface SnapshotStorage {
  getItem(key: string): string | null
  setItem(key: string, value: string): void
  removeItem(key: string): void
}

/** Server path and owner are case-sensitive: never merge two distinct auth realms. */
export function watchSnapshotKey(server: string, owner: string, resource: string): string | null {
  const normalizedServer = server.trim().replace(/\/+$/, '')
  if (!normalizedServer || !owner.trim() || !resource) return null
  return `${PREFIX}:${encodeURIComponent(normalizedServer)}:${encodeURIComponent(owner)}:${encodeURIComponent(resource)}`
}

export function readWatchSnapshot<T>(
  storage: SnapshotStorage | undefined, key: string | null,
  validate: (value: unknown) => value is T, now = Date.now(),
): WatchSnapshot<T> | null {
  if (!storage || !key) return null
  try {
    const raw = storage.getItem(key)
    if (raw === null) return null
    if (new TextEncoder().encode(raw).byteLength > WATCH_SNAPSHOT_MAX_BYTES) throw new Error('Oversize snapshot')
    const parsed: unknown = JSON.parse(raw)
    if (!row(parsed) || typeof parsed.savedAt !== 'number' || !Number.isFinite(parsed.savedAt) ||
      parsed.savedAt <= 0 || now < parsed.savedAt || now - parsed.savedAt >= WATCH_SNAPSHOT_TTL_MS || !validate(parsed.value)) {
      throw new Error('Invalid or expired snapshot')
    }
    return { value: parsed.value, savedAt: parsed.savedAt }
  } catch {
    try { storage.removeItem(key) } catch { /* storage may be unavailable */ }
    return null
  }
}

export function writeWatchSnapshot<T>(
  storage: SnapshotStorage | undefined, key: string | null, value: T,
  validate: (value: unknown) => value is T, now = Date.now(),
): boolean {
  if (!storage || !key || !validate(value) || !Number.isFinite(now) || now <= 0) return false
  try {
    const serialized = JSON.stringify({ value, savedAt: now })
    if (new TextEncoder().encode(serialized).byteLength > WATCH_SNAPSHOT_MAX_BYTES) return false
    storage.setItem(key, serialized)
    return true
  } catch { return false }
}

/** HTTP errors (including custom 403 business codes) never masquerade as offline. */
export function isWatchAuthFailure(error: unknown): boolean {
  if (!row(error)) return false
  const code = String(error.code ?? '').toUpperCase()
  return error.status === 401 || error.status === 403 || code === 'UNAUTHORIZED' || code === 'FORBIDDEN' ||
    /\b401\b|\b403\b/.test(String(error.message ?? ''))
}
export function isWatchNetworkFailure(error: unknown): boolean {
  if (isWatchAuthFailure(error)) return false
  // fetch rejects with TypeError; AbortError and HTTP/business failures must stay failures.
  if (row(error) && typeof error.status === 'number') return false
  return error instanceof TypeError || (row(error) && error.name === 'TypeError')
}

/** Cached quote freshness is historical evidence, not a live quote assertion. */
export function offlineQuotes(value: { quotes: Quote[] }): { quotes: Quote[] } {
  return { quotes: value.quotes.map(q => ({ ...q, quote_freshness: {
    ...q.quote_freshness, state: 'stale', message: '离线缓存快照，非实时行情',
  } })) }
}

export async function fetchWithWatchSnapshot<T>(args: {
  storage?: SnapshotStorage
  key: string | null
  fetchLive: () => Promise<T>
  validate: (value: unknown) => value is T
  now?: () => number
  isCurrentOwner?: () => boolean
}): Promise<WatchSnapshot<T> & { offline: boolean }> {
  const current = () => args.key !== null && (args.isCurrentOwner?.() ?? true)
  try {
    const value = await args.fetchLive()
    if (!args.validate(value)) throw new Error('自选响应格式异常')
    if (!current()) throw new Error('用户或服务器已变更，请重新加载')
    const savedAt = (args.now ?? Date.now)()
    writeWatchSnapshot(args.storage, args.key, value, args.validate, savedAt)
    return { value, savedAt, offline: false }
  } catch (error) {
    if (!current() || !isWatchNetworkFailure(error)) throw error
    const snapshot = readWatchSnapshot(args.storage, args.key, args.validate, (args.now ?? Date.now)())
    if (!snapshot) throw error
    return { ...snapshot, offline: true }
  }
}

export function cachedAtLabel(savedAt: number | null | undefined): string | null {
  return savedAt == null ? null : `缓存时间：${new Date(savedAt).toLocaleString()}`
}
