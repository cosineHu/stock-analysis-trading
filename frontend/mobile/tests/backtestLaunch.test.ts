import assert from 'node:assert/strict'
import { describe, it } from 'node:test'

import {
  appendLaunchOptions,
  clampNum,
  DEFAULT_POLICY_INPUTS,
  policyParamJson,
  type LaunchOptions,
} from '../src/lib/backtestLaunch.ts'

function optionsOf(over: Partial<LaunchOptions>): LaunchOptions {
  return {
    priceBasis: 'qfq',
    positionSizing: 'equal',
    positionPolicy: null,
    policyInputs: DEFAULT_POLICY_INPUTS,
    ...over,
  }
}

function qsOf(over: Partial<LaunchOptions>): URLSearchParams {
  const qs = new URLSearchParams({ strategy_id: 'ma_golden_cross' })
  appendLaunchOptions(qs, optionsOf(over))
  return qs
}

describe('clampNum', () => {
  it('空白/非数值 → null，有效值钳制到域', () => {
    assert.equal(clampNum('', 5, 60), null)
    assert.equal(clampNum('  ', 5, 60), null)
    assert.equal(clampNum('abc', 5, 60), null)
    assert.equal(clampNum('20', 5, 60), 20)
    assert.equal(clampNum('2', 5, 60), 5)      // 下钳
    assert.equal(clampNum('999', 5, 60), 60)   // 上钳
    assert.equal(clampNum('0.35', 0, 1), 0.35) // 小数
  })
})

describe('policyParamJson', () => {
  it('vol_target：window 取整钳制；空白不发键', () => {
    assert.equal(policyParamJson('vol_target', { ...DEFAULT_POLICY_INPUTS, window: '10' }),
      '{"window":10}')
    assert.equal(policyParamJson('vol_target', { ...DEFAULT_POLICY_INPUTS, window: '2.6' }),
      '{"window":5}')   // 钳下界 + 取整
    assert.equal(policyParamJson('vol_target', DEFAULT_POLICY_INPUTS), undefined)
    assert.equal(policyParamJson('vol_target', { ...DEFAULT_POLICY_INPUTS, window: 'abc' }),
      undefined)
  })

  it('drawdown：两键各自独立钳制，只发提供的键', () => {
    assert.equal(
      policyParamJson('drawdown', { ...DEFAULT_POLICY_INPUTS, maxDrawdown: '30' }),
      '{"max_drawdown":30}',
    )
    assert.equal(
      policyParamJson('drawdown', { ...DEFAULT_POLICY_INPUTS, floorScale: '1.5' }),
      '{"floor_scale":1}',   // 上钳
    )
    assert.equal(
      policyParamJson('drawdown', { ...DEFAULT_POLICY_INPUTS, maxDrawdown: '5', floorScale: '0' }),
      '{"max_drawdown":5,"floor_scale":0}',
    )
    assert.equal(policyParamJson('drawdown', DEFAULT_POLICY_INPUTS), undefined)
  })
})

describe('appendLaunchOptions', () => {
  it('缺省值不发键（URL 与旧链接同形）', () => {
    const qs = qsOf({})
    assert.equal(qs.get('price_basis'), null)
    assert.equal(qs.get('position_sizing'), null)
    assert.equal(qs.get('position_policy'), null)
    assert.equal(qs.get('position_policy_params'), null)
    assert.equal(qs.get('strategy_id'), 'ma_golden_cross')
  })

  it('hfq → price_basis=hfq；score_weight 直发', () => {
    assert.equal(qsOf({ priceBasis: 'hfq' }).get('price_basis'), 'hfq')
    const sw = qsOf({ positionSizing: 'score_weight' })
    assert.equal(sw.get('position_sizing'), 'score_weight')
    assert.equal(sw.get('position_policy'), null)
  })

  it('policy 组合：sizing + id + params 三键齐发', () => {
    const qs = qsOf({
      positionSizing: 'policy',
      positionPolicy: 'vol_target',
      policyInputs: { ...DEFAULT_POLICY_INPUTS, window: '10' },
    })
    assert.equal(qs.get('position_sizing'), 'policy')
    assert.equal(qs.get('position_policy'), 'vol_target')
    assert.equal(qs.get('position_policy_params'), '{"window":10}')
  })

  it('policy 缺 id 防御性不发任何键（UI 层不该出现）', () => {
    const qs = qsOf({ positionSizing: 'policy', positionPolicy: null })
    assert.equal(qs.get('position_sizing'), null)
    assert.equal(qs.get('position_policy'), null)
  })
})
