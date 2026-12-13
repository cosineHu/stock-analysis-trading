export interface AlertHistoryItem {
  ts: number
  [key: string]: unknown
}

/** ts is the record identity exposed by the current HTTP/SSE contract (not a wire event id).
 * Keep live event fields; extension projections must come from this history request,
 * never a previous ext_columns selection. Live-only rows have no fresh projection yet.
 */
export function mergeAlertHistory<T extends AlertHistoryItem>(
  history: readonly T[],
  current: readonly T[],
): T[] {
  const historyByTs = new Map<number, T>()
  for (const item of history) {
    if (Number.isFinite(item.ts)) historyByTs.set(item.ts, item)
  }

  const byTs = new Map<number, T>()
  for (const item of current) {
    if (!Number.isFinite(item.ts)) continue
    const snapshot = historyByTs.get(item.ts)
    const currentFields = Object.fromEntries(
      Object.entries(item).filter(([key]) => !key.includes('__')),
    ) as T
    byTs.set(item.ts, snapshot ? { ...snapshot, ...currentFields } : currentFields)
  }
  for (const item of history) {
    if (Number.isFinite(item.ts) && !byTs.has(item.ts)) byTs.set(item.ts, item)
  }
  return [...byTs.values()].sort((a, b) => b.ts - a.ts)
}

export function mergeAlertBatch<T extends AlertHistoryItem>(
  batch: readonly T[],
  current: readonly T[],
): T[] {
  const byTs = new Map<number, T>()
  for (const item of current) {
    if (Number.isFinite(item.ts)) byTs.set(item.ts, item)
  }
  for (const item of batch) {
    if (Number.isFinite(item.ts) && !byTs.has(item.ts)) byTs.set(item.ts, item)
  }
  return [...byTs.values()].sort((a, b) => b.ts - a.ts)
}

export function createRequestEpoch() {
  let epoch = 0
  return {
    next(): number {
      epoch += 1
      return epoch
    },
    isCurrent(requestEpoch: number): boolean {
      return requestEpoch === epoch
    },
  }
}

export function isCurrentAlertRequest(
  requests: ReturnType<typeof createRequestEpoch>,
  requestEpoch: number,
  requestFilter: string,
  currentFilter: string,
): boolean {
  return requests.isCurrent(requestEpoch) && requestFilter === currentFilter
}

export function createAlertRecoveryState() {
  let needsRecovery = false
  return {
    disconnected() {
      needsRecovery = true
    },
    foregroundReconnect() {
      needsRecovery = true
    },
    connected(): boolean {
      const recovered = needsRecovery
      needsRecovery = false
      return recovered
    },
  }
}
