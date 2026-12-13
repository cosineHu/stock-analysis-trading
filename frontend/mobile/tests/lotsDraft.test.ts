import assert from 'node:assert/strict'
import test from 'node:test'
import { parseLeadDays } from '../src/lib/lotsDraft.ts'

test('parseLeadDays preserves zero and uses one only for a blank field', () => {
  assert.equal(parseLeadDays('0'), 0)
  assert.equal(parseLeadDays(' 0 '), 0)
  assert.equal(parseLeadDays(''), 1)
  assert.equal(parseLeadDays('  '), 1)
})

test('parseLeadDays rejects negative, fractional, non-finite and unsafe values', () => {
  for (const value of ['-1', '1.5', 'NaN', 'Infinity', '9007199254740992']) {
    assert.equal(parseLeadDays(value), null, value)
  }
})
