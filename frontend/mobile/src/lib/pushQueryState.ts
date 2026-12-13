interface PushQueryState<T> {
  isPending: boolean
  isError: boolean
  data: T | null | undefined
}

export type PushVapidState = 'loading' | 'error' | 'unconfigured' | 'configured'
export type PushDevicesState = 'loading' | 'error' | 'empty' | 'ready'

export function pushVapidState(query: PushQueryState<string>): PushVapidState {
  if (query.isPending) return 'loading'
  if (query.isError && query.data == null) return 'error'
  return query.data ? 'configured' : 'unconfigured'
}

export function pushDevicesState<T>(query: PushQueryState<T[]>): PushDevicesState {
  if (query.isPending) return 'loading'
  if (query.isError && query.data == null) return 'error'
  return (query.data?.length ?? 0) > 0 ? 'ready' : 'empty'
}
