import assert from 'node:assert/strict'
import test from 'node:test'
import {
  paperCollectionState,
  paperErrorMessage,
  validatePaperOrderDraft,
} from '../src/lib/paperState.ts'

test('collection state separates initial loading, error and successful empty', () => {
  assert.deepEqual(
    paperCollectionState({ data: undefined, isPending: true, isError: false, isFetching: true }),
    { phase: 'loading', hasData: false, refreshing: false },
  )
  assert.deepEqual(
    paperCollectionState({ data: undefined, isPending: false, isError: true, isFetching: false }),
    { phase: 'error', hasData: false, refreshing: false },
  )
  assert.deepEqual(
    paperCollectionState({ data: [], isPending: false, isError: false, isFetching: false }),
    { phase: 'empty', hasData: true, refreshing: false },
  )
})

test('refresh failure keeps non-empty old data and marks it stale', () => {
  assert.deepEqual(
    paperCollectionState({ data: [{ id: 1 }], isPending: false, isError: true, isFetching: false }),
    { phase: 'stale-error', hasData: true, refreshing: false },
  )
  assert.deepEqual(
    paperCollectionState({ data: [{ id: 1 }], isPending: false, isError: false, isFetching: true }),
    { phase: 'ready', hasData: true, refreshing: true },
  )
})

test('empty refresh is not reported as a successful empty while request is pending', () => {
  assert.deepEqual(
    paperCollectionState({ data: [], isPending: false, isError: false, isFetching: true }),
    { phase: 'empty', hasData: true, refreshing: true },
  )
})

test('cached empty followed by failure is stale-error, never successful empty', () => {
  assert.deepEqual(
    paperCollectionState({ data: [], isPending: false, isError: true, isFetching: true }),
    { phase: 'stale-error', hasData: true, refreshing: false },
  )
})

test('order validation rejects empty code, fractions, unsafe and non-positive quantities', () => {
  assert.equal(validatePaperOrderDraft({ symbol: '  ', qty: '1' }), '请输入股票代码')
  assert.equal(validatePaperOrderDraft({ symbol: '600519.SH', qty: '' }), '数量必须是大于 0 的安全整数')
  assert.equal(validatePaperOrderDraft({ symbol: '600519.SH', qty: '1.5' }), '数量必须是大于 0 的安全整数')
  assert.equal(validatePaperOrderDraft({ symbol: '600519.SH', qty: '0' }), '数量必须是大于 0 的安全整数')
  assert.equal(validatePaperOrderDraft({ symbol: '600519.SH', qty: '9007199254740992' }), '数量必须是大于 0 的安全整数')
  assert.equal(validatePaperOrderDraft({ symbol: '600519.SH', qty: '100' }), null)
})

test('error message only uses non-empty Error text', () => {
  assert.equal(paperErrorMessage(new Error('委托被服务端拒绝')), '委托被服务端拒绝')
  assert.equal(paperErrorMessage(new Error('  ')), '加载失败')
  assert.equal(paperErrorMessage('network'), '加载失败')
})
