import test from 'node:test'
import assert from 'node:assert/strict'
import { syncAssistantSessions } from '../src/api/assistant.ts'
import type { AssistantSession } from '../src/api/assistant.ts'
import { Capacitor } from '@capacitor/core'
import { authApi } from '../src/api/auth.ts'
import { API_BASE_KEY, TOKEN_ACCESS_KEY, clearTokens, getSessionGeneration, getTokens, setApiBase, setRefreshedTokens, setTokens } from '../src/api/native.ts'

const session = (content: string, id = 'phone'): AssistantSession => ({
  id, title: id, createdAt: id === 'phone' ? 200 : 100,
  messages: [{ role: 'assistant', content }],
})

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(done => { resolve = done })
  return { promise, resolve }
}

function nativeScope(t: test.TestContext) {
  const oldWindow = Object.getOwnPropertyDescriptor(globalThis, 'window')
  const oldPlatform = Capacitor.isNativePlatform
  const store = new Map<string, string>()
  Object.defineProperty(globalThis, 'window', {
    configurable: true,
    value: { localStorage: {
      getItem: (key: string) => store.get(key) ?? null,
      setItem: (key: string, value: string) => store.set(key, value),
      removeItem: (key: string) => store.delete(key),
    } },
  })
  Capacitor.isNativePlatform = () => true
  setApiBase('https://a.example.test')
  setTokens('user-a', 'refresh-a')
  t.after(() => {
    clearTokens()
    Capacitor.isNativePlatform = oldPlatform
    if (oldWindow) Object.defineProperty(globalThis, 'window', oldWindow)
    else delete (globalThis as { window?: unknown }).window
  })
  return store
}

for (const action of ['login', 'register', 'logout'] as const) {
  for (const fail of [false, true]) {
    test(`Cookie ${action} ${fail ? '失败' : '成功'}收尾使认证期间排队的快照失效`, async t => {
      const oldPlatform = Capacitor.isNativePlatform
      Capacitor.isNativePlatform = () => false
      const previous = globalThis.fetch
      const authStarted = deferred<void>()
      const authGate = deferred<void>()
      const putStarted = deferred<void>()
      const putGate = deferred<void>()
      const methods: string[] = []
      globalThis.fetch = async (url, init) => {
        if (String(url).includes('/api/auth/')) {
          authStarted.resolve()
          await authGate.promise
          return fail ? json({ message: 'unavailable' }, 503) : json({ username: 'b' })
        }
        const method = init?.method ?? 'GET'
        methods.push(method)
        if (method === 'GET') return json({ sessions: [], activeId: '' })
        putStarted.resolve()
        await putGate.promise
        return json({})
      }
      t.after(() => { globalThis.fetch = previous; Capacitor.isNativePlatform = oldPlatform })
      const auth = action === 'logout' ? authApi.logout() : action === 'login'
        ? authApi.login('b', 'test-password') : authApi.register('b', 'test-password')
      const authDone = auth.then(() => true, () => false)
      await authStarted.promise
      const first = syncAssistantSessions([session('A during auth running')], 'phone')
      await putStarted.promise
      const pending = syncAssistantSessions([session('A during auth pending')], 'phone')
      authGate.resolve()
      const succeeded = await authDone
      putGate.resolve()
      await Promise.all([first, pending])
      assert.equal(succeeded, !fail)
      assert.deepEqual(methods, ['GET', 'PUT'], '认证完成后的旧 pending 不能再发请求')
    })
  }
}

test('tokenLogin 正常落盘且只在提交凭据时变更 generation；refresh 不改变身份', async t => {
  nativeScope(t)
  const previous = globalThis.fetch
  const started = deferred<void>()
  const gate = deferred<Response>()
  globalThis.fetch = async () => { started.resolve(); return gate.promise }
  t.after(() => { globalThis.fetch = previous })
  const generation = getSessionGeneration()
  const login = authApi.tokenLogin('b', 'test-password')
  await started.promise
  assert.equal(getSessionGeneration(), generation, 'token 请求不应被自己的预先 generation 变更拒绝')
  gate.resolve(json({ access_token: 'b-access', refresh_token: 'b-refresh' }))
  await login
  assert.equal(getTokens()?.accessToken, 'b-access')
  assert.equal(getSessionGeneration(), generation + 1)
  setRefreshedTokens('b-refreshed-access', 'b-refreshed-refresh')
  assert.equal(getSessionGeneration(), generation + 1)
})

for (const action of ['login', 'register', 'logout'] as const) {
  test(`Web Cookie ${action} 开始/完成均隔离旧队列，当前账号仍可同步`, async t => {
    const oldPlatform = Capacitor.isNativePlatform
    Capacitor.isNativePlatform = () => false
    const previous = globalThis.fetch
    const putStarted = deferred<void>()
    const putGate = deferred<void>()
    const authStarted = deferred<void>()
    const authGate = deferred<void>()
    const syncCalls: { method: string; body: string }[] = []
    let firstPut = true
    globalThis.fetch = async (url, init) => {
      if (String(url).includes('/api/auth/')) {
        authStarted.resolve()
        await authGate.promise
        return json(action === 'logout' ? null : { id: 2, username: 'b', nickname: '', role: 'USER' })
      }
      const method = init?.method ?? 'GET'
      syncCalls.push({ method, body: String(init?.body ?? '') })
      if (method === 'GET') return json({ sessions: [], activeId: '' })
      if (firstPut) { firstPut = false; putStarted.resolve(); await putGate.promise }
      return json({})
    }
    t.after(() => { globalThis.fetch = previous; Capacitor.isNativePlatform = oldPlatform })
    const first = syncAssistantSessions([session('A running')], 'phone')
    await putStarted.promise
    const pending = syncAssistantSessions([session('A pending secret')], 'phone')
    const auth = action === 'logout' ? authApi.logout()
      : action === 'login' ? authApi.login('b', 'test-password') : authApi.register('b', 'test-password')
    await authStarted.promise
    putGate.resolve()
    await Promise.all([first, pending])
    const beforeAuthFinished = [...syncCalls]
    authGate.resolve()
    await auth
    await syncAssistantSessions([session('B current', 'b')], 'b')
    assert.deepEqual(beforeAuthFinished.map(c => c.method), ['GET', 'PUT'])
    assert.deepEqual(syncCalls.map(c => c.method), ['GET', 'PUT', 'GET', 'PUT'])
    assert.ok(syncCalls.at(-1)?.body.includes('B current'))
  })
}

for (const change of ['logout', 'login', 'server', 'server-storage'] as const) {
  test(`deferred PUT 后排队的 A 快照不得在切换 ${change} 后执行；B 仍可同步`, async t => {
    const store = nativeScope(t)
    const previous = globalThis.fetch
    const calls: { method: string; url: string; auth: string | null; body: string }[] = []
    const started = deferred<void>()
    const gate = deferred<void>()
    let puts = 0
    globalThis.fetch = async (url, init) => {
      const method = init?.method ?? 'GET'
      calls.push({ method, url: String(url), auth: new Headers(init?.headers).get('Authorization'), body: String(init?.body ?? '') })
      if (method === 'GET') return json({ sessions: [], activeId: '' })
      if (++puts === 1) { started.resolve(); await gate.promise }
      return json({})
    }
    t.after(() => { globalThis.fetch = previous })
    const first = syncAssistantSessions([session('A running')], 'phone')
    await started.promise
    const pending = syncAssistantSessions([session('A pending secret')], 'phone')
    if (change === 'logout') clearTokens()
    else if (change === 'login') { clearTokens(); setTokens('user-b', 'refresh-b') }
    else if (change === 'server') setApiBase('https://b.example.test')
    else store.set(API_BASE_KEY, 'https://b.example.test')
    gate.resolve()
    await Promise.all([first, pending])
    const staleCalls = [...calls]
    await syncAssistantSessions([session('B current', 'b')], 'b')
    assert.deepEqual(staleCalls.map(c => c.method), ['GET', 'PUT'], '旧 pending 不得在新 scope 发任何请求')
    assert.deepEqual(calls.map(c => c.method), ['GET', 'PUT', 'GET', 'PUT'])
    assert.ok(calls[3].body.includes('B current'))
    assert.ok(!calls[3].body.includes('A pending secret'))
    assert.equal(calls[3].auth, change === 'logout' ? null : change === 'login' ? 'Bearer user-b' : 'Bearer user-a')
    assert.ok(calls[3].url.startsWith(change === 'login' || change === 'logout' ? 'https://a.example.test/' : 'https://b.example.test/'))
  })
}

test('GET 已返回但 sync await 尚未恢复时切号：PUT 前须再次检查入队 scope', async t => {
  const store = nativeScope(t)
  const previous = globalThis.fetch
  const started = deferred<void>()
  const gate = deferred<Response>()
  const methods: string[] = []
  globalThis.fetch = async (_url, init) => {
    methods.push(init?.method ?? 'GET')
    if (init?.method === 'PUT') return json({})
    started.resolve()
    return gate.promise
  }
  t.after(() => { globalThis.fetch = previous })
  // request() 做最后一次身份检查以后、外层 await 恢复以前切号。
  // activeId getter 在 client 完成检查后由同步层读取，稳定命中这条边界。
  const body = { sessions: [], get activeId() { setTokens('user-b', 'refresh-b'); return '' } }
  const response = json({})
  response.json = async () => body
  const work = syncAssistantSessions([session('A secret')], 'phone')
  await started.promise
  gate.resolve(response)
  await work
  assert.equal(store.get(TOKEN_ACCESS_KEY), 'user-b')
  assert.deepEqual(methods, ['GET'])
})

test('deferred PUT：100 次流式更新只合并下一批；旧 PUT 不可晚到覆盖最终正文', async t => {
  const previous = globalThis.fetch
  const methods: string[] = []
  const putStarted = deferred<void>()
  const firstPut = deferred<void>()
  let stored = { sessions: [session('桌面历史', 'desktop')], activeId: 'desktop' }
  let putCount = 0
  globalThis.fetch = async (_url, init) => {
    const method = init?.method ?? 'GET'
    methods.push(method)
    if (method === 'GET') return json(stored)
    const body = JSON.parse(String(init?.body)) as typeof stored
    if (++putCount === 1) {
      putStarted.resolve()
      await firstPut.promise
    }
    stored = body
    return json({})
  }
  t.after(() => { globalThis.fetch = previous })

  const first = syncAssistantSessions([session('初稿')], 'phone')
  await putStarted.promise
  const updates = Array.from({ length: 100 }, (_, i) => syncAssistantSessions([session(`最终正文-${i}`)], 'phone'))
  const whileBlocked = [...methods]
  firstPut.resolve()
  await Promise.all([first, ...updates])

  assert.deepEqual(whileBlocked, ['GET', 'PUT'], '前一个 PUT 未完成不得启动下一次 GET/PUT')
  assert.deepEqual(methods, ['GET', 'PUT', 'GET', 'PUT'])
  assert.equal(stored.sessions.find(s => s.id === 'phone')?.messages[0].content, '最终正文-99')
  assert.equal(stored.sessions.find(s => s.id === 'desktop')?.messages[0].content, '桌面历史')
  assert.equal(stored.activeId, 'phone')
})

test('GET 失败时 fail-closed：不能把未知远端当空集合整体 PUT', async t => {
  const previous = globalThis.fetch
  const methods: string[] = []
  globalThis.fetch = async (_url, init) => {
    methods.push(init?.method ?? 'GET')
    return init?.method === 'PUT' ? json({}) : json({ message: 'unavailable' }, 503)
  }
  t.after(() => { globalThis.fetch = previous })
  await syncAssistantSessions([session('本地最新正文')], 'phone')
  assert.deepEqual(methods, ['GET'])
})
