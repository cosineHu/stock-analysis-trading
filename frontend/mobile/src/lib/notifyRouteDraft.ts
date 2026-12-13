import type { NotifyRoute, NotifyRoutePut } from '../api/notify.ts'

export interface MonitorRouteDraft {
  channelIds: number[]
  throttle: string
  quietStart: string
  quietEnd: string
  enabled: boolean
}

export function initMonitorRouteDraft(existing: NotifyRoute | null): MonitorRouteDraft {
  return {
    channelIds: existing?.channel_ids ?? [],
    throttle: String(existing?.throttle_sec ?? 0),
    quietStart: existing?.quiet_start ?? '',
    quietEnd: existing?.quiet_end ?? '',
    enabled: existing?.enabled ?? true,
  }
}

export function toggleMonitorRouteChannel(draft: MonitorRouteDraft, channelId: number): MonitorRouteDraft {
  const channelIds = draft.channelIds.includes(channelId)
    ? draft.channelIds.filter(id => id !== channelId)
    : [...draft.channelIds, channelId]
  return { ...draft, channelIds }
}

export function buildMonitorRoutePut(draft: MonitorRouteDraft): {
  body: NotifyRoutePut | null
  error: string | null
} {
  const hasQuietStart = draft.quietStart !== ''
  const hasQuietEnd = draft.quietEnd !== ''
  if (hasQuietStart !== hasQuietEnd) {
    return { body: null, error: '免打扰开始与结束须同时填写或同时清空' }
  }
  if ((hasQuietStart && !/^([01]\d|2[0-3]):[0-5]\d$/.test(draft.quietStart))
    || (hasQuietEnd && !/^([01]\d|2[0-3]):[0-5]\d$/.test(draft.quietEnd))) {
    return { body: null, error: '免打扰时间须为 HH:mm 格式' }
  }
  return {
    body: {
      event_type: 'MONITOR_HIT',
      channel_ids: draft.channelIds,
      throttle_sec: Number.isFinite(Number(draft.throttle)) && Number(draft.throttle) >= 0
        ? Number(draft.throttle)
        : 0,
      quiet_start: draft.quietStart || null,
      quiet_end: draft.quietEnd || null,
      enabled: draft.enabled,
    },
    error: null,
  }
}

export function monitorRouteLoadState(input: {
  routesPending: boolean
  channelsPending: boolean
  routesError: boolean
  channelsError: boolean
}): 'loading' | 'error' | 'ready' {
  if (input.routesPending || input.channelsPending) return 'loading'
  if (input.routesError || input.channelsError) return 'error'
  return 'ready'
}
