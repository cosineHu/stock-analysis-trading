// 概念涨停热度聚合 + 昨日面解析的 node:test 锁定（M127）。
// 每条对应一个「看起来对但其实在编数」的坑：
//  - 昨日面按设备时钟推 → 月末回绕出不存在的日子、且方向可能倒序；
//  - 属性标签（融资融券/深股通）混进题材榜顶掉真题材；
//  - 基期（昨日面）缺席时填 0 → 整列「上升 N 位」的假箭头；
//  - 新上榜（昨日不在榜）谎报 delta=0 或最大跃升。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  resolvePrevFace, splitConceptLabels, limitUpSetOf, aggregateLimitHeat,
  CONCEPT_EXCLUDE,
} from '../src/lib/conceptHeat.ts'

test('resolvePrevFace：只接受严格早于今日面的日期（倒序/同日均降级）', () => {
  assert.equal(resolvePrevFace('2026-11-20', '2026-11-19'), '2026-11-19')
  // 实测过的错法：设备时钟算出的「昨日」比最新分区晚三天
  assert.equal(resolvePrevFace('2026-11-20', '2026-11-23'), null)
  assert.equal(resolvePrevFace('2026-11-20', '2026-11-20'), null)
  // 跨月/跨年方向必须对
  assert.equal(resolvePrevFace('2026-12-01', '2026-11-28'), '2026-11-28')
  assert.equal(resolvePrevFace('2027-01-04', '2026-12-31'), '2026-12-31')
  // 月末回绕会算出不存在的日子：即便格式合法也会因倒序被拒
  assert.equal(resolvePrevFace('2026-12-01', '2026-12-30'), null)
})

test('resolvePrevFace：缺值/非法格式/null → null（不请求、跃升列降级）', () => {
  assert.equal(resolvePrevFace(undefined, '2026-11-19'), null)
  assert.equal(resolvePrevFace('2026-11-20', undefined), null)
  assert.equal(resolvePrevFace('2026-11-20', null), null)
  assert.equal(resolvePrevFace('', '2026-11-19'), null)
  assert.equal(resolvePrevFace('2026/11/20', '2026-11-19'), null)
  assert.equal(resolvePrevFace('2026-11-3', '2026-11-02'), null)   // 未补零不算合法日
})

test('splitConceptLabels 按多种分隔符拆分并去空', () => {
  assert.deepEqual(splitConceptLabels('锂电池、新能源车,储能;光伏|风电/氢能'),
    ['锂电池', '新能源车', '储能', '光伏', '风电', '氢能'])
  assert.deepEqual(splitConceptLabels('  A - B  '), ['A', 'B'])
  assert.deepEqual(splitConceptLabels(''), [])
  assert.deepEqual(splitConceptLabels(null), [])
})

test('limitUpSetOf 只收 status=limit_up，且带出 boards', () => {
  const set = limitUpSetOf([
    { boards: 3, stocks: [{ symbol: 'A', status: 'limit_up' }, { symbol: 'B', status: 'broken' }] },
    { boards: 1, stocks: [{ symbol: 'C', status: 'limit_up' }, { symbol: 'D' }] },
  ])
  assert.equal(set.size, 2)
  assert.equal(set.get('A'), 3)
  assert.equal(set.get('C'), 1)
  assert.equal(set.has('B'), false, '炸板不算涨停')
  assert.equal(set.has('D'), false, 'status 缺失不臆造涨停')
})

test('属性标签被排除，真题材才上榜', () => {
  assert.equal(CONCEPT_EXCLUDE.has('融资融券'), true)
  const rows = [{ symbol: 'A', gn: '融资融券、深股通、锂电池' }]
  const out = aggregateLimitHeat(rows, r => r.gn, new Map([['A', 1]]), null)
  assert.deepEqual(out.map(x => x.label), ['锂电池'])
  assert.equal(out[0].count, 1)
})

test('今日无涨停 → 空数组（不拿昨日面凑数）', () => {
  const rows = [{ symbol: 'A', gn: '锂电池' }]
  assert.deepEqual(aggregateLimitHeat(rows, r => r.gn, new Map(), new Map([['A', 5]])), [])
})

test('昨日面缺席 → delta 整列 undefined（不填 0、不造「上升」）', () => {
  const rows = [
    { symbol: 'A', gn: '锂电池' },
    { symbol: 'B', gn: '锂电池、光伏' },
  ]
  const today = new Map([['A', 1], ['B', 1]])
  for (const prev of [null, new Map()]) {
    const out = aggregateLimitHeat(rows, r => r.gn, today, prev)
    assert.equal(out.length, 2)
    for (const x of out) assert.equal(x.delta, undefined)
  }
})

test('delta = 昨日位次 − 今日位次；新上榜（昨日无排名）→ undefined', () => {
  const rows = [
    { symbol: 'A', gn: '锂电池' },
    { symbol: 'B', gn: '光伏' },
    { symbol: 'C', gn: '风电' },
  ]
  const today = new Map([['A', 1], ['B', 1], ['C', 1]])   // 三题材各 1 只
  const prev = new Map([['A', 1], ['B', 1]])              // 昨日只有锂电池/光伏在榜
  const out = aggregateLimitHeat(rows, r => r.gn, today, prev)
  assert.deepEqual(out.map(x => x.label), ['锂电池', '光伏', '风电'])
  const byLabel = new Map(out.map(x => [x.label, x]))
  assert.equal(byLabel.get('锂电池')!.delta, 0, '位次未变 → 0（不是 undefined）')
  assert.equal(byLabel.get('风电')!.delta, undefined, '新上榜不得谎报跃升')
})

test('排名跃升如实为负（掉位）而不是取绝对值', () => {
  const rows = [
    { symbol: 'A', gn: '锂电池' },
    { symbol: 'B', gn: '光伏' },
    { symbol: 'C', gn: '光伏' },
  ]
  const today = new Map([['A', 1], ['B', 1], ['C', 1]])   // 光伏 2 只领跑、锂电池 1 只
  const prevOnlyA = new Map([['A', 1]])                   // 昨日仅锂电池在榜 → rank0
  const out = aggregateLimitHeat(rows, r => r.gn, today, prevOnlyA)
  assert.equal(out[0].label, '光伏')
  assert.equal(out.find(x => x.label === '锂电池')!.delta, -1, '掉位如实为负')
})