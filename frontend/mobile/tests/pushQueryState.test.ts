import test from 'node:test'
import assert from 'node:assert/strict'

import { pushDevicesState, pushVapidState } from '../src/lib/pushQueryState.ts'

test('VAPID query error is distinct from successful unconfigured state', () => {
  assert.equal(pushVapidState({ isPending: false, isError: true, data: undefined }), 'error')
  assert.equal(pushVapidState({ isPending: false, isError: false, data: '' }), 'unconfigured')
  assert.equal(pushVapidState({ isPending: true, isError: false, data: undefined }), 'loading')
  assert.equal(pushVapidState({ isPending: false, isError: false, data: 'public-key' }), 'configured')
})

test('device-list query error is distinct from a successful empty result', () => {
  assert.equal(pushDevicesState({ isPending: false, isError: true, data: undefined }), 'error')
  assert.equal(pushDevicesState({ isPending: false, isError: false, data: [] }), 'empty')
  assert.equal(pushDevicesState({ isPending: true, isError: false, data: undefined }), 'loading')
  assert.equal(pushDevicesState({ isPending: false, isError: false, data: [{ id: 1 }] }), 'ready')
})

test('cached data remains usable when a background refresh fails', () => {
  assert.equal(pushVapidState({ isPending: false, isError: true, data: 'cached-key' }), 'configured')
  assert.equal(pushDevicesState({ isPending: false, isError: true, data: [{ id: 1 }] }), 'ready')
})
