import test from 'node:test'
import assert from 'node:assert/strict'

import { parseAiAnalyzeEvent } from '../src/lib/analyzeStream.ts'

// M61/M62 AI 分析流事件解析——AiAnalyzeTspController 四条 NDJSON 流共用事件族
// （AiAnalyzeEvents 工厂镜像）。锁：snake_case 键、非法/未知行静默忽略（ping
// 心跳不炸消费端）、delta/error 缺字段视为非法不造空事件、meta 各流键缺省。

test('复盘 meta：as_of/emotion/summary 透传（snake_case）', () => {
  const ev = parseAiAnalyzeEvent(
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

test('个股 meta：symbol/close/summary（levels 对象不透传——UI 用不上）', () => {
  const ev = parseAiAnalyzeEvent(
    '{"type":"meta","symbol":"600519.SH","summary":"关键价位摘要","levels":{"sr":[]},"close":1460.21}',
  )
  assert.deepEqual(ev, { type: 'meta', symbol: '600519.SH', summary: '关键价位摘要', close: 1460.21 })
})

test('轮动 meta：days/summary；财务 meta：symbol/periods', () => {
  assert.deepEqual(
    parseAiAnalyzeEvent('{"type":"meta","days":20,"summary":"轮动摘要"}'),
    { type: 'meta', days: 20, summary: '轮动摘要' },
  )
  assert.deepEqual(
    parseAiAnalyzeEvent('{"type":"meta","symbol":"600519.SH","periods":4,"summary":"财务摘要"}'),
    { type: 'meta', symbol: '600519.SH', periods: 4, summary: '财务摘要' },
  )
})

test('delta/error/done/ping 各事件形态', () => {
  assert.deepEqual(parseAiAnalyzeEvent('{"type":"delta","content":"今日"}'), {
    type: 'delta',
    content: '今日',
  })
  assert.deepEqual(parseAiAnalyzeEvent('{"type":"error","message":"暂无市场数据"}'), {
    type: 'error',
    message: '暂无市场数据',
  })
  assert.deepEqual(parseAiAnalyzeEvent('{"type":"done"}'), { type: 'done' })
  assert.deepEqual(parseAiAnalyzeEvent('{"type":"ping"}'), { type: 'ping' })
})

test('空行/非法 JSON/未知 type → null（静默忽略不炸）', () => {
  assert.equal(parseAiAnalyzeEvent(''), null)
  assert.equal(parseAiAnalyzeEvent('   '), null)
  assert.equal(parseAiAnalyzeEvent('{not-json'), null)
  assert.equal(parseAiAnalyzeEvent('{"type":"mystery"}'), null)
})

test('delta 缺 content / error 缺 message → null（不造空事件）', () => {
  assert.equal(parseAiAnalyzeEvent('{"type":"delta"}'), null)
  assert.equal(parseAiAnalyzeEvent('{"type":"error"}'), null)
  assert.equal(parseAiAnalyzeEvent('{"type":"delta","content":""}'), null)
})

test('emotion_score 非有限数不透传（不臆造）；days/periods 须为数字', () => {
  assert.deepEqual(parseAiAnalyzeEvent('{"type":"meta","emotion_score":null,"emotion_label":"修复"}'), {
    type: 'meta',
    emotion_label: '修复',
  })
  assert.deepEqual(parseAiAnalyzeEvent('{"type":"meta","days":"20"}'), { type: 'meta' })
})
