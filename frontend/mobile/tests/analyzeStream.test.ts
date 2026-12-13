import test from 'node:test'
import assert from 'node:assert/strict'

import { Capacitor } from '@capacitor/core'
import { aiAnalyzeStream } from '../src/api/analyze.ts'
import { assistantChatStream } from '../src/api/assistant.ts'
import { API_BASE_KEY, TOKEN_ACCESS_KEY, setTokens } from '../src/api/native.ts'
import { ApiError } from '../src/api/client.ts'
import { parseAiAnalyzeEvent } from '../src/lib/analyzeStream.ts'

function setupStream(t: test.TestContext, chunks: Uint8Array[], native = true) {
  const oldFetch = globalThis.fetch
  const oldPlatform = Capacitor.isNativePlatform
  const oldWindow = Object.getOwnPropertyDescriptor(globalThis, 'window')
  const store = new Map([[API_BASE_KEY, 'https://stream.example.test'], [TOKEN_ACCESS_KEY, 'access-only']])
  const calls: { input: RequestInfo | URL; init?: RequestInit }[] = []
  let cancelled = false
  const response = new Response(new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(chunk)
      controller.close()
    },
    cancel() { cancelled = true },
  }))
  Object.defineProperty(globalThis, 'window', {
    configurable: true,
    value: {
      localStorage: {
        getItem: (key: string) => store.get(key) ?? null,
        setItem: (key: string, value: string) => store.set(key, value),
        removeItem: (key: string) => store.delete(key),
      },
      location: { pathname: '/m/assistant', replace() {} },
    },
  })
  Capacitor.isNativePlatform = () => native
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ input, init })
    return response
  }) as typeof fetch
  t.after(() => {
    globalThis.fetch = oldFetch
    Capacitor.isNativePlatform = oldPlatform
    if (oldWindow) Object.defineProperty(globalThis, 'window', oldWindow)
    else delete (globalThis as { window?: unknown }).window
  })
  return { calls, response, cancelled: () => cancelled }
}

const encode = (text: string) => new TextEncoder().encode(text)

for (const kind of ['assistant', 'analyze'] as const) {
  test(`${kind} 使用公共认证传输：UTF8跨chunk、多事件、CRLF、坏行与无换行末行`, async t => {
    const prefix = encode('{"type":"delta","content":"')
    const text = encode('{"type":"delta","content":"中文"}\r\n\nnot-json\n{"type":"ping"}\n{"type":"done"}')
    const ctx = setupStream(t, [text.slice(0, prefix.length + 1), text.slice(prefix.length + 1)])
    const signal = new AbortController().signal
    const stream = kind === 'assistant'
      ? assistantChatStream({ messages: [{ role: 'user', content: '问' }] }, signal)
      : aiAnalyzeStream('/api/analyze/recap', { days: 2 }, signal)
    const events = []
    for await (const event of stream) events.push(event)
    assert.deepEqual(events, [{ type: 'delta', content: '中文' }, { type: 'ping' }, { type: 'done' }])
    const call = ctx.calls[0]
    assert.equal(call.input, `https://stream.example.test${kind === 'assistant' ? '/api/custom/assistant/chat' : '/api/analyze/recap'}`)
    assert.equal(new Headers(call.init?.headers).get('Authorization'), 'Bearer access-only')
    assert.equal(new Headers(call.init?.headers).get('Content-Type'), 'application/json')
    assert.equal(call.init?.method, 'POST')
    assert.equal(call.init?.body, kind === 'assistant' ? '{"messages":[{"role":"user","content":"问"}]}' : '{"days":2}')
    assert.equal(call.init?.signal, signal)
    assert.equal(ctx.response.body?.locked, false)
  })

  test(`${kind} 提前return取消reader并释放锁`, async t => {
    const ctx = setupStream(t, [encode('{"type":"ping"}\n{"type":"done"}\n')])
    const stream = kind === 'assistant' ? assistantChatStream({ messages: [] }) : aiAnalyzeStream('/api/analyze/recap', {})
    assert.deepEqual((await stream.next()).value, { type: 'ping' })
    await stream.return(undefined)
    assert.equal(ctx.response.body?.locked, false)
    assert.equal(ctx.cancelled(), false, '已关闭的源只需释放reader')
  })
}

for (const kind of ['assistant', 'analyze'] as const) {
  for (const exit of ['return', 'abort', 'session'] as const) {
    test(`${kind} 未关闭reader在${exit}时取消并释放锁，不再交付旧事件`, async t => {
      setupStream(t, [])
      let cancelCount = 0
      const response = new Response(new ReadableStream<Uint8Array>({
        start(controller) { controller.enqueue(encode('{"type":"ping"}\n{"type":"done"}\n')) },
        cancel() { cancelCount++ },
      }))
      globalThis.fetch = (async () => response) as typeof fetch
      const controller = new AbortController()
      const stream = kind === 'assistant'
        ? assistantChatStream({ messages: [] }, controller.signal)
        : aiAnalyzeStream('/api/analyze/recap', {}, controller.signal)
      assert.deepEqual((await stream.next()).value, { type: 'ping' })
      if (exit === 'return') await stream.return(undefined)
      else {
        if (exit === 'abort') controller.abort()
        else setTokens('other-account', 'other-refresh')
        await assert.rejects(stream.next(), (error: unknown) => exit === 'abort'
          ? error instanceof DOMException && error.name === 'AbortError'
          : error instanceof ApiError && error.code === 'SESSION-CHANGED')
      }
      assert.equal(cancelCount, 1)
      assert.equal(response.body?.locked, false)
    })
  }
}

test('等待下一chunk期间abort立即拒绝并cancel/release reader', async t => {
  setupStream(t, [])
  let cancelled = false
  let readStarted!: () => void
  const started = new Promise<void>(resolve => { readStarted = resolve })
  const response = new Response(new ReadableStream<Uint8Array>({
    pull() { readStarted() },
    cancel() { cancelled = true },
  }))
  globalThis.fetch = (async () => response) as typeof fetch
  const controller = new AbortController()
  const stream = aiAnalyzeStream('/api/analyze/recap', {}, controller.signal)
  const rejected = assert.rejects(stream.next(), (error: unknown) => error instanceof DOMException && error.name === 'AbortError')
  await started
  controller.abort()
  await rejected
  assert.equal(cancelled, true)
  assert.equal(response.body?.locked, false)
})

for (const kind of ['assistant', 'analyze'] as const) {
  test(`${kind} HTTP失败使用错误文案，不把JSON错误当流事件`, async t => {
    setupStream(t, [])
    globalThis.fetch = (async () => new Response('{"type":"delta","content":"not-an-event","detail":"拒绝访问"}', { status: 403 })) as typeof fetch
    const stream = kind === 'assistant' ? assistantChatStream({ messages: [] }) : aiAnalyzeStream('/api/analyze/recap', {})
    await assert.rejects(stream.next(), (error: unknown) => {
      assert.ok(error instanceof ApiError)
      assert.equal(error.message, '拒绝访问')
      assert.equal(error.status, 403)
      return true
    })
  })
}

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
