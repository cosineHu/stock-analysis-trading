import { useEffect, useReducer, useSyncExternalStore } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { authApi } from '../api/auth'
import { getApiBase, getSessionGeneration, isNative } from '../api/native'
import { QUOTE_REFRESH_MS } from '../api/watch'
import {
  fetchWithWatchSnapshot, isWatchAuthFailure, isWatchNetworkFailure, isWatchSnapshotCurrent,
  WATCH_SNAPSHOT_TTL_MS, WatchServerScope, watchSnapshotKey,
  type SnapshotStorage,
} from '../lib/watchOfflineSnapshot'

const runtimeScope = new WatchServerScope()
function serverIdentity(): string {
  if (isNative()) return getApiBase()
  return typeof window === 'undefined' ? '' : window.location.origin
}
function serverGeneration(server: string): number {
  return runtimeScope.enter(server)
}
function browserStorage(): SnapshotStorage | undefined {
  try { return typeof localStorage === 'undefined' ? undefined : localStorage } catch { return undefined }
}
function subscribeNetwork(notify: () => void) {
  window.addEventListener('online', notify)
  window.addEventListener('offline', notify)
  return () => {
    window.removeEventListener('online', notify)
    window.removeEventListener('offline', notify)
  }
}
export function useWatchOnline() {
  return useSyncExternalStore(subscribeNetwork, () => navigator.onLine, () => true)
}

/** No persisted identity: cold offline access fails closed until /auth/me succeeds.
 * Logout clears React Query; an in-flight response cannot revive its old owner.
 */
export function useWatchSnapshot<T>(resource: 'entries' | 'quotes' | 'groups', liveFetch: () => Promise<T>, validate: (value: unknown) => value is T) {
  const client = useQueryClient()
  const server = serverIdentity()
  const session = getSessionGeneration()
  const generation = serverGeneration(server)
  const meKey = ['auth', 'watch-owner', server, generation, session] as const
  const me = useQuery({
    queryKey: meKey, queryFn: authApi.me, staleTime: 0, retry: false,
    networkMode: 'always', refetchOnReconnect: 'always',
  })
  const identity = me.data
  const verified = !client.getQueryState(meKey)?.isInvalidated && identity && typeof identity.username === 'string' && identity.username.trim() &&
    Number.isSafeInteger(identity.id) && identity.id !== null && identity.id >= 0 &&
    (!me.isError || isWatchNetworkFailure(me.error))
  const owner = verified ? `${identity.id}:${identity.username}` : null
  const key = owner ? watchSnapshotKey(server, owner, resource) : null
  const queryKey = ['watchlist', resource, server, owner, generation, session] as const
  const result = useQuery({
    queryKey,
    enabled: !!key && !me.isFetching,
    retry: false, staleTime: 0, networkMode: 'always',
    refetchOnReconnect: 'always', refetchInterval: resource === 'quotes' ? QUOTE_REFRESH_MS : false,
    queryFn: async ({ signal }) => {
      try {
        return await fetchWithWatchSnapshot({
          storage: browserStorage(), key, fetchLive: liveFetch, validate,
          isCurrentOwner: () => !signal.aborted && serverIdentity() === server && getSessionGeneration() === session && client.getQueryData(meKey) === identity &&
            !client.getQueryState(meKey)?.isInvalidated,
        })
      } catch (error) {
        if (isWatchAuthFailure(error) && client.getQueryData(meKey) === identity) {
          client.setQueryData(meKey, null)
        }
        throw error
      }
    },
  })
  const [, refreshAge] = useReducer((age: number) => age + 1, 0)
  const savedAt = result.data?.savedAt
  useEffect(() => {
    if (savedAt == null) return
    const delay = savedAt + WATCH_SNAPSHOT_TTL_MS - Date.now()
    if (delay <= 0) return
    const timer = setTimeout(refreshAge, delay)
    return () => clearTimeout(timer)
  }, [savedAt])
  const expired = !!result.data && !isWatchSnapshotCurrent(result.data)
  const ownerError = !owner && !me.isFetching ? me.error ?? new Error('请联网确认登录身份后查看自选快照') : null
  const snapshotError = expired ? new Error('自选快照已过期，请联网刷新') : null
  return {
    ...result,
    // Never let React Query's last success survive an explicit auth/validation failure.
    data: owner && !me.isFetching && !result.isError && !expired ? result.data : undefined,
    isPending: me.isFetching || (!ownerError && result.isPending),
    isError: !!ownerError || result.isError || expired,
    error: ownerError ?? result.error ?? snapshotError,
    owner,
    server,
    isCurrentOwner: () => !!owner && serverIdentity() === server && getSessionGeneration() === session && client.getQueryData(meKey) === identity &&
      !client.getQueryState(meKey)?.isInvalidated && client.getQueryState(meKey)?.status === 'success',
  }
}
