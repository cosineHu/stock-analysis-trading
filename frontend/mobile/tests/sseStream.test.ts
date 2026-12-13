import test from 'node:test'
import assert from 'node:assert/strict'

import { Capacitor } from '@capacitor/core'
import { ApiError } from '../src/api/client.ts'
import { readSseStream } from '../src/api/sseStream.ts'
import { API_BASE_KEY, TOKEN_ACCESS_KEY, TOKEN_REFRESH_KEY, setTokens } from '../src/api/native.ts'

const encode = (text: string) => new TextEncoder().encode(text)

function stubFetch(t: test.TestContext, response: Response) {
  const oldFetch = globalThis.fetch
  const oldPlatform = Capacitor.isNativePlatform
  const calls: { input: RequestInfo | URL; init?: RequestInit }[] = []
  Capacitor.isNativePlatform = () => false
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ input, init })
    return response
  }) as typeof fetch
  t.after(() => {
    globalThis.fetch = oldFetch
    Capacitor.isNativePlatform = oldPlatform
  })
  return calls
}

function responseFromChunks(chunks: Uint8Array[], init?: ResponseInit, cancel?: () => void) {
  return new Response(new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(chunk)
      controller.close()
    },
    cancel,
  }), init)
}

test('按字节chunk解析多个SSE帧，UTF-8字符可跨chunk', async t => {
  const bytes = encode('data: 第一帧\n\ndata: 中\ndata: 文\n\n')
  const response = responseFromChunks(Array.from(bytes, byte => Uint8Array.of(byte)))
  const calls = stubFetch(t, response)
  const init: RequestInit = { method: 'GET', headers: { Accept: 'text/event-stream' } }

  const frames = []
  for await (const frame of readSseStream('/api/stream', init)) frames.push(frame)

  assert.deepEqual(frames, [
    { event: 'message', data: '第一帧' },
    { event: 'message', data: '中\n文' },
  ])
  assert.equal(calls[0]?.input, '/api/stream')
  assert.equal(calls[0]?.init?.method, 'GET')
  assert.equal(response.body?.locked, false)
})

test('忽略注释心跳，解析CRLF、多行data及event/id/retry字段', async t => {
  const wire = ': heartbeat\r\nevent: quote\r\nid: wire-7\r\nretry: 1500\r\ndata: line one\r\ndata: line two\r\n\r\ndata: plain\r\n\r\n'
  const response = responseFromChunks(Array.from(encode(wire), byte => Uint8Array.of(byte)))
  stubFetch(t, response)

  const frames = []
  for await (const frame of readSseStream('/stream')) frames.push(frame)

  assert.deepEqual(frames, [
    { event: 'quote', data: 'line one\nline two', id: 'wire-7', retry: 1500 },
    { event: 'message', data: 'plain' },
  ])
})

test('HTTP失败优先展示JSON detail/message/errMessage文案', async t => {
  stubFetch(t, new Response(JSON.stringify({ detail: 'detail文案', message: 'message文案', errMessage: 'err文案' }), { status: 403, statusText: 'Forbidden' }))
  const stream = readSseStream('/denied')
  await assert.rejects(stream.next(), /detail文案/)

  stubFetch(t, new Response(JSON.stringify({ message: 'message文案' }), { status: 500 }))
  await assert.rejects(readSseStream('/failed').next(), /message文案/)

  stubFetch(t, new Response(JSON.stringify({ errMessage: 'err文案' }), { status: 400 }))
  await assert.rejects(readSseStream('/bad').next(), /err文案/)
})

test('AbortSignal在等待chunk时拒绝并取消reader、释放锁', async t => {
  let cancelCount = 0
  let readStarted!: () => void
  const started = new Promise<void>(resolve => { readStarted = resolve })
  const response = new Response(new ReadableStream<Uint8Array>({
    start(controller) { controller.enqueue(encode(': heartbeat\n')) },
    pull() { readStarted() },
    cancel() { cancelCount++ },
  }))
  stubFetch(t, response)
  const controller = new AbortController()
  const stream = readSseStream('/slow', { signal: controller.signal })

  const rejected = assert.rejects(stream.next(), (error: unknown) => error instanceof DOMException && error.name === 'AbortError')
  await started
  await new Promise<void>(resolve => setImmediate(resolve))
  controller.abort()
  await rejected

  assert.equal(cancelCount, 1)
  assert.equal(response.body?.locked, false)
})

test('onOpen在成功握手且reader就绪时只触发一次，不等待业务帧', async t => {
  const response = new Response(new ReadableStream<Uint8Array>())
  stubFetch(t, response)
  let opened = 0
  let notifyOpen!: () => void
  const ready = new Promise<void>(resolve => { notifyOpen = resolve })
  const controller = new AbortController()
  const stream = readSseStream('/idle', { signal: controller.signal }, {
    onOpen() {
      assert.equal(response.body?.locked, true)
      opened++
      notifyOpen()
    },
  })
  const rejected = assert.rejects(stream.next(), { name: 'AbortError' })
  await ready
  controller.abort()
  await rejected
  assert.equal(opened, 1)
  assert.equal(response.body?.locked, false)
})

test('提前return取消未完成响应并释放reader lock', async t => {
  let cancelCount = 0
  const response = new Response(new ReadableStream<Uint8Array>({
    start(controller) { controller.enqueue(encode('data: first\n\n')) },
    cancel() { cancelCount++ },
  }))
  stubFetch(t, response)
  const stream = readSseStream('/live')

  assert.deepEqual((await stream.next()).value, { event: 'message', data: 'first' })
  await stream.return(undefined)

  assert.equal(cancelCount, 1)
  assert.equal(response.body?.locked, false)
})

test('注释/仅metadata不派发；空data可派发；未知字段、非法retry/id不污染帧', async t => {
  const wire = ': heartbeat\n\nevent: ignored\nid: ignored\nretry: 99\n\n'
    + 'unknown: ignored\nevent:\nid: valid\nid: invalid\0id\nretry: 123\nretry: -1\nretry: 12x\nretry: 9007199254740992\ndata\ndata:  two spaces\n\n'
    + 'id:\nretry: 0\ndata:\n\ndata: no id\n\ndata: incomplete'
  stubFetch(t, responseFromChunks([encode(wire)]))
  const frames = []
  for await (const frame of readSseStream('/edge')) frames.push(frame)
  assert.deepEqual(frames, [
    { event: 'message', data: '\n two spaces', id: 'valid', retry: 123 },
    { event: 'message', data: '', id: '', retry: 0 },
    { event: 'message', data: 'no id' },
  ])
})

test('CR单独换行与结尾无空行事件遵循SSE分派规则', async t => {
  stubFetch(t, responseFromChunks(Array.from(encode('data: first\r\rdata: incomplete\n'), byte => Uint8Array.of(byte))))
  const frames = []
  for await (const frame of readSseStream('/cr')) frames.push(frame)
  assert.deepEqual(frames, [{ event: 'message', data: 'first' }])
})

test('HTTP非JSON错误回退status且不调用onOpen', async t => {
  const response = responseFromChunks([encode('not JSON')], { status: 502, statusText: 'Bad Gateway' })
  stubFetch(t, response)
  let opened = false
  await assert.rejects(readSseStream('/failed', undefined, { onOpen() { opened = true } }).next(), /502 Bad Gateway/)
  assert.equal(opened, false)
  assert.equal(response.body?.locked, false)
})

test('HTTP错误体读取挂起时abort取消reader并释放锁', async t => {
  let cancelled = 0
  let readStarted!: () => void
  const started = new Promise<void>(resolve => { readStarted = resolve })
  const response = new Response(new ReadableStream<Uint8Array>({
    start(controller) { controller.enqueue(encode('{"detail":"')) },
    pull() { readStarted() },
    cancel() { cancelled++ },
  }), { status: 503 })
  stubFetch(t, response)
  const controller = new AbortController()
  const rejected = assert.rejects(readSseStream('/failed', { signal: controller.signal }).next(), { name: 'AbortError' })
  await started
  await new Promise<void>(resolve => setImmediate(resolve))
  controller.abort()
  await rejected
  assert.equal(cancelled, 1)
  assert.equal(response.body?.locked, false)
})

test('同chunk剩余帧在abort后不再交付', async t => {
  let cancelled = 0
  const response = new Response(new ReadableStream<Uint8Array>({
    start(controller) { controller.enqueue(encode('data: first\n\ndata: second\n\n')) },
    cancel() { cancelled++ },
  }))
  const calls = stubFetch(t, response)
  const controller = new AbortController()
  const stream = readSseStream('/live', { signal: controller.signal })
  assert.deepEqual((await stream.next()).value, { event: 'message', data: 'first' })
  assert.equal(calls[0]?.init?.signal, controller.signal)
  controller.abort()
  await assert.rejects(stream.next(), { name: 'AbortError' })
  assert.equal(cancelled, 1)
  assert.equal(response.body?.locked, false)
})

test('onOpen抛错仍取消并释放响应reader', async t => {
  let cancelled = 0
  const response = new Response(new ReadableStream<Uint8Array>({ cancel() { cancelled++ } }))
  stubFetch(t, response)
  await assert.rejects(readSseStream('/live', undefined, { onOpen() { throw new Error('open failed') } }).next(), /open failed/)
  assert.equal(cancelled, 1)
  assert.equal(response.body?.locked, false)
})

test('缺少body的成功响应抛明确错误，onOpen不触发', async t => {
  stubFetch(t, new Response(null, { status: 204 }))
  await assert.rejects(readSseStream('/empty', undefined, { onOpen() { assert.fail('must not open') } }).next(), /响应无 body/)
})

test('预先abort不发请求，保留AbortError', async t => {
  const calls = stubFetch(t, new Response('data: unexpected\n\n'))
  const controller = new AbortController()
  controller.abort()
  await assert.rejects(readSseStream('/aborted', { signal: controller.signal }).next(), { name: 'AbortError' })
  assert.equal(calls.length, 0)
})

test('同一SSE连接切换账号后拒绝旧事件并取消reader', async t => {
  const oldWindow = Object.getOwnPropertyDescriptor(globalThis, 'window')
  const oldFetch = globalThis.fetch
  const oldPlatform = Capacitor.isNativePlatform
  const store = new Map<string, string>([
    [API_BASE_KEY, 'https://stream.example.test'],
    [TOKEN_ACCESS_KEY, 'account-a'],
    [TOKEN_REFRESH_KEY, 'refresh-a'],
  ])
  Object.defineProperty(globalThis, 'window', {
    configurable: true,
    value: { localStorage: {
      getItem: (key: string) => store.get(key) ?? null,
      setItem: (key: string, value: string) => store.set(key, value),
      removeItem: (key: string) => store.delete(key),
    }, location: { pathname: '/m/alerts', replace() {} } },
  })
  Capacitor.isNativePlatform = () => true
  let cancelled = 0
  const response = new Response(new ReadableStream<Uint8Array>({
    start(controller) { controller.enqueue(encode('data: first\n\ndata: stale\n\n')) },
    cancel() { cancelled++ },
  }))
  globalThis.fetch = (async () => response) as typeof fetch
  t.after(() => {
    globalThis.fetch = oldFetch
    Capacitor.isNativePlatform = oldPlatform
    if (oldWindow) Object.defineProperty(globalThis, 'window', oldWindow)
    else delete (globalThis as { window?: unknown }).window
  })

  const stream = readSseStream('/api/events')
  assert.deepEqual((await stream.next()).value, { event: 'message', data: 'first' })
  setTokens('account-b', 'refresh-b')
  await assert.rejects(stream.next(), (error: unknown) =>
    error instanceof ApiError && error.code === 'SESSION-CHANGED',
  )
  assert.equal(cancelled, 1)
  assert.equal(response.body?.locked, false)
})
