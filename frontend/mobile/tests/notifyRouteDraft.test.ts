import test from 'node:test'
import assert from 'node:assert/strict'

import {
  buildMonitorRoutePut,
  initMonitorRouteDraft,
  monitorRouteLoadState,
  toggleMonitorRouteChannel,
} from '../src/lib/notifyRouteDraft.ts'

const existing = {
  event_type: 'MONITOR_HIT',
  channel_ids: [3, 7],
  throttle_sec: 90,
  quiet_start: '22:00',
  quiet_end: '07:00',
  enabled: false,
  updated_at: '2026-12-12T12:00:00Z',
}

test('draft initializes from the loaded route without fallback-on-empty semantics', () => {
  assert.deepEqual(initMonitorRouteDraft(existing), {
    channelIds: [3, 7],
    throttle: '90',
    quietStart: '22:00',
    quietEnd: '07:00',
    enabled: false,
  })
})

test('clearing both quiet-hour inputs emits explicit nulls instead of restoring existing values', () => {
  const draft = initMonitorRouteDraft(existing)
  draft.quietStart = ''
  draft.quietEnd = ''

  const result = buildMonitorRoutePut(draft)
  assert.equal(result.error, null)
  assert.deepEqual(result.body, {
    event_type: 'MONITOR_HIT',
    channel_ids: [3, 7],
    throttle_sec: 90,
    quiet_start: null,
    quiet_end: null,
    enabled: false,
  })
})

test('channel edits preserve selected channels while quiet hours are temporarily invalid', () => {
  const draft = initMonitorRouteDraft(existing)
  draft.quietStart = ''
  assert.equal(buildMonitorRoutePut(draft).body, null)
  const changed = toggleMonitorRouteChannel(draft, 9)
  assert.deepEqual(changed.channelIds, [3, 7, 9])
  assert.equal(changed.quietStart, '')
  assert.equal(changed.quietEnd, '07:00')
})

test('quiet hours must be supplied or cleared as a pair', () => {
  const startOnly = initMonitorRouteDraft(existing)
  startOnly.quietEnd = ''
  assert.match(buildMonitorRoutePut(startOnly).error ?? '', /同时填写或同时清空/)

  const endOnly = initMonitorRouteDraft(existing)
  endOnly.quietStart = ''
  assert.match(buildMonitorRoutePut(endOnly).error ?? '', /同时填写或同时清空/)
})

test('valid quiet-hour values produce a save payload', () => {
  const draft = initMonitorRouteDraft(existing)
  const result = buildMonitorRoutePut(draft)
  assert.equal(result.error, null)
  assert.equal(result.body?.quiet_start, '22:00')
  assert.equal(result.body?.quiet_end, '07:00')
})

test('invalid quiet-hour text is rejected before save', () => {
  const draft = initMonitorRouteDraft(existing)
  draft.quietStart = '24:00'
  assert.match(buildMonitorRoutePut(draft).error ?? '', /HH:mm/)
})

test('route/channel load failures are unknown configuration, never an empty editable state', () => {
  assert.equal(monitorRouteLoadState({ routesPending: false, channelsPending: false, routesError: true, channelsError: false }), 'error')
  assert.equal(monitorRouteLoadState({ routesPending: false, channelsPending: false, routesError: false, channelsError: true }), 'error')
  assert.equal(monitorRouteLoadState({ routesPending: true, channelsPending: false, routesError: false, channelsError: false }), 'loading')
  assert.equal(monitorRouteLoadState({ routesPending: false, channelsPending: false, routesError: false, channelsError: false }), 'ready')
})
