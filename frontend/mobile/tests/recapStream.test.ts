import test from 'node:test'
import assert from 'node:assert/strict'

import { parseRecapAnalyzeEvent } from '../src/lib/recapStream.ts'

// M61 AI 复盘流事件解析——POST /api/market-recap/analyze 的 NDJSON 事件族
// （AiAnalyzeEvents 工厂镜像）。锁：snake_case 键、非法/未知行静默忽略（ping
// 心跳不炸消费端）、delta/error 缺字段视为非法不造空事件。

test('meta 透传 as_of/emotion/summary（snake_case）', () => {
  const ev = parseRecapAnalyzeEvent(
    '{"type":"meta","as_of":"2026-11-20","emotion_score":72.5,"emotion_label":"修复","summary":"三大指数数据在位"}',
  )
  assert.deepEqual(ev, {
    type: 'meta',
    as_of: '2026-11-20',
    emotion_score: 72.5,
    emotion_label: '修复',
    summary: '三大指数数据在位',
  })
})

test('meta 缺键省略（后端键缺 = null 语义如实）', () => {
  const ev = parseRecapAnalyzeEvent('{"type":"meta","as_of":"2026-11-20","summary":"x"}')
  assert.deepEqual(ev, { type: 'meta', as_of: '2026-11-20', summary: 'x' })
})

test('delta/error/done/ping 各事件形态', () => {
  assert.deepEqual(parseRecapAnalyzeEvent('{"type":"delta","content":"今日"}'), {
    type: 'delta',
    content: '今日',
  })
  assert.deepEqual(parseRecapAnalyzeEvent('{"type":"error","message":"暂无市场数据"}'), {
    type: 'error',
    message: '暂无市场数据',
  })
  assert.deepEqual(parseRecapAnalyzeEvent('{"type":"done"}'), { type: 'done' })
  assert.deepEqual(parseRecapAnalyzeEvent('{"type":"ping"}'), { type: 'ping' })
})

test('空行/非法 JSON/未知 type → null（静默忽略不炸）', () => {
  assert.equal(parseRecapAnalyzeEvent(''), null)
  assert.equal(parseRecapAnalyzeEvent('   '), null)
  assert.equal(parseRecapAnalyzeEvent('{not-json'), null)
  assert.equal(parseRecapAnalyzeEvent('{"type":"mystery"}'), null)
})

test('delta 缺 content / error 缺 message → null（不造空事件）', () => {
  assert.equal(parseRecapAnalyzeEvent('{"type":"delta"}'), null)
  assert.equal(parseRecapAnalyzeEvent('{"type":"error"}'), null)
  assert.equal(parseRecapAnalyzeEvent('{"type":"delta","content":""}'), null)
})

test('emotion_score 非有限数不透传（不臆造）', () => {
  const ev = parseRecapAnalyzeEvent(
    '{"type":"meta","emotion_score":null,"emotion_label":"修复"}',
  )
  assert.deepEqual(ev, { type: 'meta', emotion_label: '修复' })
})
