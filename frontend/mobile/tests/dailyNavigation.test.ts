import { test } from 'node:test'
import assert from 'node:assert/strict'
import { parseDailyLocation, updateDailyLocation } from '../src/lib/dailyNavigation.ts'

test('parses a shareable report URL and its one-based list page', () => {
  assert.deepEqual(parseDailyLocation('?page=3&report=morning%2F2026-12-13'), {
    page: 2,
    reportId: 'morning/2026-12-13',
  })
})

test('defaults invalid, zero, and unsafe pages to the first page', () => {
  for (const search of ['?page=0', '?page=-1', '?page=abc', '?page=9007199254740992']) {
    assert.equal(parseDailyLocation(search).page, 0, search)
  }
})

test('updates report and page while preserving unrelated query parameters', () => {
  const search = updateDailyLocation('?filter=close&page=4', { page: 2, reportId: 'a b' })
  assert.deepEqual(parseDailyLocation(search), { page: 2, reportId: 'a b' })
  assert.equal(new URLSearchParams(search).get('filter'), 'close')
})

test('removes report and first-page parameters when returning to the list', () => {
  assert.equal(updateDailyLocation('?page=3&report=r&filter=close', {
    page: 0,
    reportId: null,
  }), '?filter=close')
})
