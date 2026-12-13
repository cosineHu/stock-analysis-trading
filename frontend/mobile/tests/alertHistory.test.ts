import assert from 'node:assert/strict'
import test from 'node:test'
import {
  createAlertRecoveryState,
  createRequestEpoch,
  isCurrentAlertRequest,
  mergeAlertHistory,
} from '../src/lib/alertHistory.ts'

type Alert = { ts: number; message: string }

const alert = (ts: number, message = `alert-${ts}`): Alert => ({ ts, message })

test('history refresh merges live alerts, deduplicates by ts, and sorts newest first', () => {
  const current = [alert(300, 'live'), alert(200, 'existing')]
  const history = [alert(100), alert(300, 'stored'), alert(400), alert(200, 'stored')]

  assert.deepEqual(mergeAlertHistory(history, current), [
    alert(400), alert(300, 'live'), alert(200, 'existing'), alert(100),
  ])
})

test('history refresh replaces stale extension projections but preserves live event fields', () => {
  const live = { ...alert(300, 'live'), old__column: 1 }
  const snapshot = { ...alert(300, 'stored'), new__column: 2 }

  assert.deepEqual(mergeAlertHistory([snapshot], [live]), [
    { ...alert(300, 'live'), new__column: 2 },
  ])
})

test('foreground reconnect retains recovery requirement after retry counter reset', () => {
  const recovery = createAlertRecoveryState()

  assert.equal(recovery.connected(), false)
  recovery.disconnected()
  recovery.foregroundReconnect()
  assert.equal(recovery.connected(), true)
  assert.equal(recovery.connected(), false)
})

test('only the newest response for the current filter may apply', () => {
  const requests = createRequestEpoch()
  const oldFilterRequest = requests.next()
  const currentFilterRequest = requests.next()

  assert.equal(isCurrentAlertRequest(requests, currentFilterRequest, 'new-spec', 'new-spec'), true)
  assert.equal(isCurrentAlertRequest(requests, oldFilterRequest, 'old-spec', 'new-spec'), false)
  assert.equal(isCurrentAlertRequest(requests, currentFilterRequest, 'old-spec', 'new-spec'), false)
})
