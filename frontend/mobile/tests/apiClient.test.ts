import test from 'node:test'
import assert from 'node:assert/strict'
import { Capacitor } from '@capacitor/core'

import { ApiError, apiDelete, apiGet, apiPost, apiPut, rawStreamingFetch } from '../src/api/client.ts'
import {
  API_BASE_KEY,
  TOKEN_ACCESS_KEY,
  TOKEN_REFRESH_KEY,
  clearTokens,
  setApiBase,
  setTokens,
} from '../src/api/native.ts'
import { watchApi } from '../src/api/watch.ts'

type FetchCall = { input: RequestInfo | URL; init?: RequestInit }

function setup(t: test.TestContext, native = true) {
  const store = new Map<string, string>([
    [API_BASE_KEY, 'https://api.example.test/'],
    [TOKEN_ACCESS_KEY, 'old-access'],
    [TOKEN_REFRESH_KEY, 'refresh-1'],
  ])
  const redirects: string[] = []
  const calls: FetchCall[] = []
  const oldWindow = Object.getOwnPropertyDescriptor(globalThis, 'window')
  const oldFetch = globalThis.fetch
  const oldPlatform = Capacitor.isNativePlatform

  Object.defineProperty(globalThis, 'window', {
    configurable: true,
    value: {
      localStorage: {
        getItem: (key: string) => store.get(key) ?? null,
        setItem: (key: string, value: string) => store.set(key, value),
        removeItem: (key: string) => store.delete(key),
      },
      location: { pathname: '/m/watch', replace: (path: string) => redirects.push(path) },
    },
  })
  Capacitor.isNativePlatform = () => native
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ input, init })
    return jsonResponse({ success: true, data: null })
  }) as typeof fetch

  t.after(() => {
    globalThis.fetch = oldFetch
    Capacitor.isNativePlatform = oldPlatform
    if (oldWindow) Object.defineProperty(globalThis, 'window', oldWindow)
    else delete (globalThis as { window?: unknown }).window
  })
  return { store, calls, redirects, setFetch: (fetcher: typeof fetch) => { globalThis.fetch = fetcher } }
}

function jsonResponse(body: unknown, status = 200, statusText = 'OK'): Response {
  return new Response(JSON.stringify(body), {
    status,
    statusText,
    headers: { 'Content-Type': 'application/json' },
  })
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(done => { resolve = done })
  return { promise, resolve }
}

function headersOf(call: FetchCall): Headers {
  return new Headers(call.init?.headers)
}

// 可控 refresh 闸门：不靠 sleep 猜时序，测试可在刷新未完成时改变会话身份。
function pendingRefresh(t: test.TestContext) {
  const ctx = setup(t)
  const started = deferred<void>()
  const response = deferred<Response>()
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    ctx.calls.push({ input, init })
    if (String(input).endsWith('/api/auth/token/refresh')) {
      started.resolve()
      return response.promise
    }
    if (new Headers(init?.headers).get('Authorization') === 'Bearer new-access') {
      return jsonResponse({ success: true, data: { replayed: true } })
    }
    return jsonResponse({ success: false }, 401, 'Unauthorized')
  }) as typeof fetch)
  return { ...ctx, started: started.promise, finish: response.resolve }
}

const refreshedPair = { access_token: 'new-access', refresh_token: 'refresh-2' }

function isUnauthorized(error: unknown): boolean {
  return error instanceof ApiError && error.status === 401 && error.code === 'UNAUTHORIZED'
}

test('GET/POST/PUT/DELETE 统一走原生认证传输并保留方法与 JSON body', async t => {
  const { calls } = setup(t)
  await apiGet('/probe')
  await apiPost('/probe', { value: 'post' })
  await apiPut('/probe', { value: 'put' })
  await apiDelete('/probe')

  assert.deepEqual(calls.map(call => [call.input, call.init?.method]), [
    ['https://api.example.test/api/probe', 'GET'],
    ['https://api.example.test/api/probe', 'POST'],
    ['https://api.example.test/api/probe', 'PUT'],
    ['https://api.example.test/api/probe', 'DELETE'],
  ])
  for (const call of calls) {
    assert.equal(headersOf(call).get('Authorization'), 'Bearer old-access')
    assert.equal(call.init?.credentials, 'same-origin')
  }
  assert.equal(headersOf(calls[0]).get('Accept'), 'application/json')
  assert.equal(headersOf(calls[1]).get('Content-Type'), 'application/json')
  assert.equal(calls[1].init?.body, JSON.stringify({ value: 'post' }))
  assert.equal(calls[2].init?.body, JSON.stringify({ value: 'put' }))
  assert.equal(calls[3].init?.body, undefined)
})

test('watchlist DELETE 调用统一客户端并编码路径参数', async t => {
  const { calls } = setup(t)
  await watchApi.remove('600000.SH/A')
  assert.equal(calls.length, 1)
  assert.equal(calls[0].input, 'https://api.example.test/api/watchlist/600000.SH%2FA')
  assert.equal(calls[0].init?.method, 'DELETE')
  assert.equal(headersOf(calls[0]).get('Authorization'), 'Bearer old-access')
})

test('加入自选分组使用增量成员端点而非互斥指派', async t => {
  const { calls } = setup(t)
  await watchApi.addSymbolToGroup('600000.SH/A', 'g 3')
  assert.equal(calls.length, 1)
  assert.equal(calls[0].input, 'https://api.example.test/api/watchlist/groups/g%203/members/600000.SH%2FA')
  assert.equal(calls[0].init?.method, 'POST')
  assert.equal(calls[0].init?.body, undefined)
})

test('刷新成功后重放得到 200，持久化旋转 token 并保留 DELETE 请求', async t => {
  const ctx = pendingRefresh(t)
  const result = apiDelete('/refresh-ok')
  await ctx.started
  ctx.finish(jsonResponse(refreshedPair))
  assert.deepEqual(await result, { replayed: true })
  assert.equal(ctx.calls.length, 3)
  assert.equal(ctx.calls[2].init?.method, 'DELETE')
  assert.equal(ctx.store.get(TOKEN_ACCESS_KEY), 'new-access')
  assert.equal(ctx.store.get(TOKEN_REFRESH_KEY), 'refresh-2')
  assert.deepEqual(ctx.redirects, [])
})

test('并发 401 合流为一次 refresh，两个原请求均用新 token 重放', async t => {
  const ctx = pendingRefresh(t)
  const results = Promise.all([apiGet('/concurrent-a'), apiPost('/concurrent-b', { value: 1 })])
  await ctx.started
  ctx.finish(jsonResponse(refreshedPair))
  assert.deepEqual(await results, [{ replayed: true }, { replayed: true }])
  assert.equal(ctx.calls.filter(call => String(call.input).endsWith('/api/auth/token/refresh')).length, 1)
  assert.equal(ctx.calls.length, 5)
  const replayed = ctx.calls.filter(call => headersOf(call).get('Authorization') === 'Bearer new-access')
  assert.deepEqual(replayed.map(call => call.init?.method).sort(), ['GET', 'POST'])
  assert.equal(replayed.find(call => call.init?.method === 'POST')?.init?.body, JSON.stringify({ value: 1 }))
  assert.equal(ctx.store.get(TOKEN_REFRESH_KEY), 'refresh-2')
  assert.deepEqual(ctx.redirects, [])
})

test('并发请求的迟到 401 复用已完成刷新，不再用旋转前 refresh', async t => {
  const ctx = pendingRefresh(t)
  const late401 = deferred<Response>()
  const fetchWithRefresh = globalThis.fetch
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    if (String(input).endsWith('/late') && new Headers(init?.headers).get('Authorization') === 'Bearer old-access') {
      ctx.calls.push({ input, init })
      return late401.promise
    }
    return fetchWithRefresh(input, init)
  }) as typeof fetch)
  const early = apiGet('/early')
  const late = apiGet('/late')
  await ctx.started
  ctx.finish(jsonResponse(refreshedPair))
  assert.deepEqual(await early, { replayed: true })
  late401.resolve(jsonResponse({ success: false }, 401, 'Unauthorized'))
  assert.deepEqual(await late, { replayed: true })
  assert.equal(ctx.calls.filter(call => String(call.input).endsWith('/api/auth/token/refresh')).length, 1)
  assert.deepEqual(ctx.redirects, [])
})

for (const outcome of ['success', 'failure'] as const) {
  for (const change of ['logout', 'server', 'login', 'same-tokens-login', 'server-roundtrip'] as const) {
    test(`刷新中 ${change}：旧 refresh ${outcome} 不写回、不重放、不清新会话、不跳转`, async t => {
      const ctx = pendingRefresh(t)
      const rejected = assert.rejects(apiDelete('/stale-refresh'), isUnauthorized)
      await ctx.started
      if (change === 'logout') clearTokens()
      if (change === 'server' || change === 'server-roundtrip') setApiBase('https://other.example.test')
      if (change === 'server-roundtrip') setApiBase('https://api.example.test')
      if (change === 'login') setTokens('account-b-access', 'account-b-refresh')
      if (change === 'same-tokens-login') setTokens('old-access', 'refresh-1')
      const expectedStore = [...ctx.store]
      ctx.finish(outcome === 'success'
        ? jsonResponse(refreshedPair)
        : jsonResponse({ success: false }, 401, 'Unauthorized'))
      await rejected
      assert.deepEqual([...ctx.store], expectedStore)
      assert.equal(ctx.calls.length, 2, '仅原请求与 refresh，禁止向旧服务器重放')
      assert.deepEqual(ctx.redirects, [])
    })
  }
}

test('旧请求等待初始 401 时新账号登录，不能刷新、清除或重定向新会话', async t => {
  const ctx = setup(t)
  const response = deferred<Response>()
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    ctx.calls.push({ input, init })
    return response.promise
  }) as typeof fetch)
  const rejected = assert.rejects(apiGet('/initial-pending'), isUnauthorized)
  setTokens('account-b-access', 'account-b-refresh')
  response.resolve(jsonResponse({ success: false }, 401, 'Unauthorized'))
  await rejected
  assert.equal(ctx.calls.length, 1)
  assert.equal(ctx.store.get(TOKEN_ACCESS_KEY), 'account-b-access')
  assert.equal(ctx.store.get(TOKEN_REFRESH_KEY), 'account-b-refresh')
  assert.deepEqual(ctx.redirects, [])
})

test('刷新后重放尚未返回时新登录，重放的旧 401 不得清除新 token', async t => {
  const ctx = pendingRefresh(t)
  const replayStarted = deferred<void>()
  const replayResponse = deferred<Response>()
  const refreshFetch = globalThis.fetch
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    if (new Headers(init?.headers).get('Authorization') === 'Bearer new-access') {
      ctx.calls.push({ input, init })
      replayStarted.resolve()
      return replayResponse.promise
    }
    return refreshFetch(input, init)
  }) as typeof fetch)
  const rejected = assert.rejects(apiGet('/replay-pending'), isUnauthorized)
  await ctx.started
  ctx.finish(jsonResponse(refreshedPair))
  await replayStarted.promise
  setTokens('account-b-access', 'account-b-refresh')
  replayResponse.resolve(jsonResponse({ success: false }, 401, 'Unauthorized'))
  await rejected
  assert.equal(ctx.store.get(TOKEN_ACCESS_KEY), 'account-b-access')
  assert.equal(ctx.store.get(TOKEN_REFRESH_KEY), 'account-b-refresh')
  assert.deepEqual(ctx.redirects, [])
})

for (const replay of [false, true]) {
  for (const phase of ['fetch', 'json'] as const) {
    for (const change of ['logout', 'login', 'server'] as const) {
      test(`${replay ? '重放' : '普通'}成功响应在 ${phase} 等待时 ${change}，拒绝返回旧会话数据`, async t => {
        const ctx = setup(t)
        const started = deferred<void>()
        const response = deferred<Response>()
        const body = deferred<unknown>()
        ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
          ctx.calls.push({ input, init })
          if (String(input).endsWith('/api/auth/token/refresh')) return jsonResponse(refreshedPair)
          if (replay && new Headers(init?.headers).get('Authorization') === 'Bearer old-access') {
            return jsonResponse({ success: false }, 401, 'Unauthorized')
          }
          if (phase === 'fetch') {
            started.resolve()
            return response.promise
          }
          const result = jsonResponse(null)
          result.json = () => {
            started.resolve()
            return body.promise
          }
          return result
        }) as typeof fetch)

        const rejected = assert.rejects(apiGet('/auth/me'), (error: unknown) => {
          assert.ok(error instanceof ApiError)
          assert.equal(error.code, 'SESSION-CHANGED')
          assert.equal(error.status, 200)
          return true
        })
        await started.promise
        if (change === 'logout') clearTokens()
        if (change === 'login') setTokens('account-b-access', 'account-b-refresh')
        if (change === 'server') setApiBase('https://other.example.test')
        const expectedStore = [...ctx.store]
        const oldUser = { success: true, data: { username: 'account-a' } }
        if (phase === 'fetch') response.resolve(jsonResponse(oldUser))
        else body.resolve(oldUser)
        await rejected
        assert.deepEqual([...ctx.store], expectedStore)
        assert.deepEqual(ctx.redirects, [])
      })
    }
  }
}

test('其他请求同会话 refresh 轮换后，普通 200 仍可返回', async t => {
  const ctx = pendingRefresh(t)
  const body = deferred<unknown>()
  const readingJson = deferred<void>()
  const refreshFetch = globalThis.fetch
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    if (String(input).endsWith('/auth/me')) {
      const response = jsonResponse(null)
      response.json = () => {
        readingJson.resolve()
        return body.promise
      }
      return response
    }
    return refreshFetch(input, init)
  }) as typeof fetch)
  const me = apiGet('/auth/me')
  await readingJson.promise
  const refresh = apiDelete('/rotate')
  await ctx.started
  ctx.finish(jsonResponse(refreshedPair))
  assert.deepEqual(await refresh, { replayed: true })
  body.resolve({ success: true, data: { username: 'same-account' } })
  assert.deepEqual(await me, { username: 'same-account' })
})

test('token login 200 可返回凭据，再落库并请求新账号数据', async t => {
  const ctx = setup(t)
  ctx.setFetch((async (input: RequestInfo | URL) => {
    if (String(input).endsWith('/api/auth/token/login')) return jsonResponse(refreshedPair)
    return jsonResponse({ success: true, data: { username: 'new-account' } })
  }) as typeof fetch)
  const pair = await apiPost<typeof refreshedPair>('/api/auth/token/login', { username: 'new-account' })
  assert.deepEqual(pair, refreshedPair)
  setTokens(pair.access_token, pair.refresh_token)
  assert.deepEqual(await apiGet('/auth/me'), { username: 'new-account' })
  assert.deepEqual(ctx.redirects, [])
})

test('401 刷新后仅重放一次，重放仍 401 时清 token', async t => {
  const ctx = setup(t)
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    ctx.calls.push({ input, init })
    if (String(input).endsWith('/api/auth/token/refresh')) {
      return jsonResponse({ access_token: 'new-access', refresh_token: 'refresh-2' })
    }
    return jsonResponse({ success: false, errCode: 'AUTH-401', errMessage: 'expired' }, 401, 'Unauthorized')
  }) as typeof fetch)

  await assert.rejects(apiDelete('/probe'), (error: unknown) => {
    assert.ok(error instanceof ApiError)
    assert.equal(error.code, 'UNAUTHORIZED')
    assert.equal(error.status, 401)
    return true
  })
  assert.equal(ctx.calls.length, 3, '原请求一次 + refresh 一次 + 重放一次')
  assert.equal(ctx.calls[1].input, 'https://api.example.test/api/auth/token/refresh')
  const refreshBody = JSON.parse(String(ctx.calls[1].init?.body)) as Record<string, string>
  assert.match(refreshBody.device_id, /.+/)
  assert.equal(refreshBody.refresh_token, 'refresh-1')
  assert.equal(headersOf(ctx.calls[0]).get('Authorization'), 'Bearer old-access')
  assert.equal(headersOf(ctx.calls[2]).get('Authorization'), 'Bearer new-access')
  assert.equal(ctx.store.has(TOKEN_ACCESS_KEY), false)
  assert.equal(ctx.store.has(TOKEN_REFRESH_KEY), false)
})

test('刷新失败不重放并清除原生 token', async t => {
  const ctx = setup(t)
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    ctx.calls.push({ input, init })
    return jsonResponse({ success: false }, 401, 'Unauthorized')
  }) as typeof fetch)

  await assert.rejects(apiGet('/private'), (error: unknown) => error instanceof ApiError && error.code === 'UNAUTHORIZED' && error.status === 401)
  assert.equal(ctx.calls.length, 2)
  assert.equal(ctx.calls[1].input, 'https://api.example.test/api/auth/token/refresh')
  assert.equal(ctx.store.has(TOKEN_ACCESS_KEY), false)
  assert.equal(ctx.store.has(TOKEN_REFRESH_KEY), false)
})

test('HTTP 400/403 COLA 业务错误保留响应状态码', async t => {
  const ctx = setup(t)
  const responses = [400, 403].map(status =>
    jsonResponse({ success: false, errCode: `HTTP-${status}`, errMessage: 'request denied' }, status, 'Error'),
  )
  ctx.setFetch((async () => responses.shift()!) as typeof fetch)

  for (const status of [400, 403]) {
    await assert.rejects(apiGet(`/status-${status}`), (error: unknown) => {
      assert.ok(error instanceof ApiError)
      assert.equal(error.status, status)
      assert.equal(error.code, `HTTP-${status}`)
      return true
    })
  }
})

test('COLA 成功解包、业务失败映射和服务端 5xx 友好错误', async t => {
  const ctx = setup(t)
  const responses = [
    jsonResponse({ success: true, data: { id: 7 } }),
    jsonResponse({ rows: [{ symbol: '600000.SH' }], as_of: '2026-12-12' }),
    jsonResponse({ success: false, errCode: 'WATCH-404', errMessage: '自选项不存在' }),
    jsonResponse({ timestamp: 'now', status: 500, error: 'Internal Server Error' }, 500, 'Internal Server Error'),
  ]
  ctx.setFetch((async () => responses.shift()!) as typeof fetch)

  assert.deepEqual(await apiGet('/ok'), { id: 7 })
  assert.deepEqual(await apiGet('/bare-projection'), {
    rows: [{ symbol: '600000.SH' }],
    as_of: '2026-12-12',
  })
  await assert.rejects(apiPost('/business-error', {}), (error: unknown) => {
    assert.ok(error instanceof ApiError)
    assert.equal(error.message, '自选项不存在')
    assert.equal(error.code, 'WATCH-404')
    assert.equal(error.status, 200)
    return true
  })
  await assert.rejects(apiPut('/server-error', {}), (error: unknown) => {
    assert.ok(error instanceof ApiError)
    assert.equal(error.message, '服务端处理失败（已记录），请稍后重试或联系管理员')
    assert.equal(error.status, 500)
    return true
  })
})

test('token 登录端点 401 保留 COLA 错误与状态码且不刷新', async t => {
  const ctx = setup(t)
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    ctx.calls.push({ input, init })
    return jsonResponse({ success: false, errCode: 'LOGIN-FAIL', errMessage: '凭证错误' }, 401, 'Unauthorized')
  }) as typeof fetch)

  await assert.rejects(apiPost('/api/auth/token/login', {}), (error: unknown) => {
    assert.ok(error instanceof ApiError)
    assert.equal(error.status, 401)
    assert.equal(error.code, 'LOGIN-FAIL')
    assert.equal(error.message, '凭证错误')
    return true
  })
  assert.equal(ctx.calls.length, 1)
})

test('raw streaming fetch：原生 API base、Bearer、POST JSON body 与 signal 原样传递', async t => {
  const { calls } = setup(t)
  const controller = new AbortController()
  const body = JSON.stringify({ prompt: '逐流' })
  const response = jsonResponse({ stream: true })
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ input, init })
    return response
  }) as typeof fetch

  const streamedResponse = await rawStreamingFetch('/api/custom/assistant/chat', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body,
    signal: controller.signal,
  })
  assert.equal(streamedResponse, response)
  assert.equal(response.bodyUsed, false)
  assert.equal(response.body?.locked, false)
  assert.equal(calls[0].input, 'https://api.example.test/api/custom/assistant/chat')
  assert.equal(headersOf(calls[0]).get('Authorization'), 'Bearer old-access')
  assert.equal(headersOf(calls[0]).get('Content-Type'), 'application/json')
  assert.equal(calls[0].init?.body, body)
  assert.equal(calls[0].init?.signal, controller.signal)
  assert.equal(calls[0].init?.credentials, 'same-origin')
})

test('raw streaming fetch：Web 使用同源 cookie，不加 Bearer', async t => {
  const { calls } = setup(t, false)
  await rawStreamingFetch('/api/analyze/stream', { method: 'POST', body: '{}' })
  assert.equal(calls[0].input, '/api/analyze/stream')
  assert.equal(headersOf(calls[0]).get('Authorization'), null)
  assert.equal(calls[0].init?.credentials, 'same-origin')
})

test('raw streaming fetch：401 refresh 后仅重放一次并返回未消费 Response', async t => {
  const ctx = setup(t)
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    ctx.calls.push({ input, init })
    if (String(input).endsWith('/api/auth/token/refresh')) return jsonResponse(refreshedPair)
    if (headersOf({ input, init }).get('Authorization') === 'Bearer new-access') {
      return new Response('stream-body', { status: 200 })
    }
    return jsonResponse({ detail: 'expired' }, 401, 'Unauthorized')
  }) as typeof fetch)
  const response = await rawStreamingFetch('/api/custom/assistant/chat', {
    method: 'POST', body: '{"messages":[]}',
  })
  assert.equal(ctx.calls.length, 3)
  assert.equal(headersOf(ctx.calls[0]).get('Authorization'), 'Bearer old-access')
  assert.equal(headersOf(ctx.calls[2]).get('Authorization'), 'Bearer new-access')
  assert.equal(ctx.calls[2].init?.body, '{"messages":[]}')
  assert.equal(await response.text(), 'stream-body')
  assert.deepEqual(ctx.redirects, [])
})

test('stream 与普通 API 的并发401共用 refresh，取消一个等待者不影响另一个', async t => {
  const ctx = pendingRefresh(t)
  const controller = new AbortController()
  const stream = rawStreamingFetch('/api/custom/assistant/chat', { method: 'POST', body: '{}', signal: controller.signal })
  const rejected = assert.rejects(stream, (error: unknown) => error instanceof DOMException && error.name === 'AbortError')
  const normal = apiGet('/ordinary')
  await ctx.started
  controller.abort()
  await rejected
  ctx.finish(jsonResponse(refreshedPair))
  assert.deepEqual(await normal, { replayed: true })
  assert.equal(ctx.calls.filter(call => String(call.input).endsWith('/api/auth/token/refresh')).length, 1)
  assert.equal(ctx.calls.filter(call => String(call.input).endsWith('/api/custom/assistant/chat')).length, 1)
  assert.equal(ctx.store.get(TOKEN_ACCESS_KEY), 'new-access')
})

for (const refreshed of [false, true]) {
  test(`raw streaming fetch：${refreshed ? '重放仍401' : '刷新失败'}不循环且清凭据`, async t => {
    const ctx = setup(t)
    ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
      ctx.calls.push({ input, init })
      if (refreshed && String(input).endsWith('/api/auth/token/refresh')) return jsonResponse(refreshedPair)
      return jsonResponse({ detail: 'expired' }, 401)
    }) as typeof fetch)
    const response = await rawStreamingFetch('/api/custom/assistant/chat', { method: 'POST', body: '{}' })
    assert.equal(response.status, 401)
    assert.equal(response.bodyUsed, false)
    assert.equal(ctx.calls.length, refreshed ? 3 : 2)
    assert.equal(ctx.store.has(TOKEN_ACCESS_KEY), false)
    assert.deepEqual(ctx.redirects, ['/login'])
  })
}

for (const change of ['login', 'server', 'logout'] as const) {
  test(`raw streaming fetch：refresh等待中${change}不覆盖、不重放、不跳转`, async t => {
    const ctx = pendingRefresh(t)
    const rejected = assert.rejects(rawStreamingFetch('/api/custom/assistant/chat', { method: 'POST', body: '{}' }),
      (error: unknown) => error instanceof ApiError && error.code === 'SESSION-CHANGED')
    await ctx.started
    if (change === 'login') setTokens('account-b-access', 'account-b-refresh')
    if (change === 'server') setApiBase('https://other.example.test')
    if (change === 'logout') clearTokens()
    const expected = [...ctx.store]
    ctx.finish(jsonResponse(refreshedPair))
    await rejected
    assert.deepEqual([...ctx.store], expected)
    assert.equal(ctx.calls.length, 2)
    assert.deepEqual(ctx.redirects, [])
  })
}

test('raw streaming fetch：响应前切换会话拒绝旧 body 且不改动新账号', async t => {
  const ctx = setup(t)
  const pending = deferred<Response>()
  ctx.setFetch((async (input: RequestInfo | URL, init?: RequestInit) => {
    ctx.calls.push({ input, init })
    return pending.promise
  }) as typeof fetch)
  const rejected = assert.rejects(rawStreamingFetch('/api/custom/assistant/chat', { method: 'POST', body: '{}' }),
    (error: unknown) => error instanceof ApiError && error.code === 'SESSION-CHANGED')
  setTokens('account-b-access', 'account-b-refresh')
  pending.resolve(new Response('old stream'))
  await rejected
  assert.equal(ctx.store.get(TOKEN_ACCESS_KEY), 'account-b-access')
  assert.equal(ctx.store.get(TOKEN_REFRESH_KEY), 'account-b-refresh')
  assert.deepEqual(ctx.redirects, [])
})

test('raw streaming fetch：fetch 拒绝被传播且不产生 unhandledrejection', async t => {
  const { setFetch } = setup(t)
  const failure = new Error('network down')
  setFetch((async () => { throw failure }) as typeof fetch)
  const unhandled: unknown[] = []
  const onUnhandled = (reason: unknown) => unhandled.push(reason)
  process.on('unhandledRejection', onUnhandled)
  try {
    await assert.rejects(rawStreamingFetch('/api/custom/assistant/chat', {
      signal: new AbortController().signal,
    }), error => error === failure)
    await new Promise<void>(resolve => setImmediate(resolve))
    assert.deepEqual(unhandled, [])
  } finally {
    process.removeListener('unhandledRejection', onUnhandled)
  }
})

test('raw streaming fetch：AbortSignal 透传，底层 AbortError 不被包装', async t => {
  const { setFetch } = setup(t)
  const controller = new AbortController()
  setFetch((async (_input: RequestInfo | URL, init?: RequestInit) => {
    assert.equal(init?.signal, controller.signal)
    throw new DOMException('Aborted', 'AbortError')
  }) as typeof fetch)
  await assert.rejects(rawStreamingFetch('/api/custom/assistant/chat', {
    method: 'POST', signal: controller.signal,
  }), (error: unknown) => error instanceof DOMException && error.name === 'AbortError')
})

test('ApiError 原有一参/两参构造保留兼容且无 HTTP 响应时 status 为 null', () => {
  assert.equal(new ApiError('error').status, null)
  const error = new ApiError('error', 'CODE')
  assert.equal(error.status, null)
  assert.equal(error.code, 'CODE')
})

test('Web 请求保持同源 cookie，不发送 Bearer；401 跳转 Web 登录页', async t => {
  const ctx = setup(t, false)
  await apiDelete('/web')
  assert.equal(ctx.calls[0].input, '/api/web')
  assert.equal(ctx.calls[0].init?.credentials, 'same-origin')
  assert.equal(headersOf(ctx.calls[0]).get('Authorization'), null)

  ctx.setFetch((async () => jsonResponse({ success: false }, 401, 'Unauthorized')) as typeof fetch)
  await assert.rejects(apiGet('/private'), (error: unknown) => error instanceof ApiError && error.code === 'UNAUTHORIZED' && error.status === 401)
  assert.deepEqual(ctx.redirects, ['/m/login'])
})
