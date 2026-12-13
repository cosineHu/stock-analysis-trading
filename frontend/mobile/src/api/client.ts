// 同源 /api fetch 薄封装 —— ai-research/api.ts 同构（spec 架构落点）。
//
// 后端契约（票 01 / api-contract）：
//  - 业务失败：HTTP 4xx/5xx + COLA 信封 { success, errCode, errMessage, message, detail }
//    → ApiError(message, code)；
//  - COLA SingleResponse 成功（HTTP 200 + { success: true, data }）→ 解包返回 data；
//    TSP 风格裸投影（如 GET /api/data/status 直返 Map）无 success 字段 → 原样返回；
//  - 401：统一跳 /m/login（Redis session cookie 失效即未登录，spec Q2 零新认证面）。
//
// 鉴权 = cookie：同源 fetch 默认携带，显式 credentials: 'same-origin' 仅作声明。
//
// 原生分支（M10a 票03，Web 行为零变化——所有原生路径均经 isNative() 门控）：
//  - fetch 走绝对地址 apiBase + path（apiBase 存 localStorage，见 native.ts；
//    未配置 → 抛 ApiNoEndpointError，由页面引导到设置输入）；
//  - 持 token → Authorization: Bearer <access_token>（与后端 cookie session 并存的双通道）；
//  - 401 且持 refresh → 自动 POST /api/auth/token/refresh 一次并重放原请求；
//    重放仍 401 / refresh 失效 → 清 token 抛未认证（照常跳登录页）；
//  - token 登录/刷新端点自身 401 不做 refresh（防环），直接透出信封 errMessage。
import {
  clearTokens,
  getApiBase,
  getSessionGeneration,
  getTokens,
  hasRefreshToken,
  isNative,
  isTokenAuthPath,
  joinApiBase,
  parseTokenPair,
  setRefreshedTokens,
  type TokenPair,
} from './native.ts'

export class ApiError extends Error {
  /** COLA errCode（如 USER-LOGIN-FAIL）；HTTP 层错误无码时为空串 */
  readonly code: string
  /** HTTP 状态码；未关联 HTTP 响应时为 null */
  readonly status: number | null

  constructor(message: string, code = '', status: number | null = null) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.status = status
  }
}

/** 原生环境未配置 API 地址（默认空 → 页面引导到设置输入；Web 恒不抛） */
export class ApiNoEndpointError extends Error {
  readonly code = 'NO-API-BASE'

  constructor() {
    super('尚未配置后端 API 地址，请先在设置中填写')
    this.name = 'ApiNoEndpointError'
  }
}

interface ColaEnvelope {
  success?: boolean
  errCode?: string
  errMessage?: string
  /** GlobalExceptionHandler 兼容附加（desktop 前端读 detail/message 渲染） */
  message?: string
  detail?: string
}

/** 统一登录页路径（vite base + router basename = /m/；原生壳 basename='/'，见 main.tsx） */
export const LOGIN_PATH = '/m/login'

/** 当前环境登录页路径（Web /m/login；原生 /login） */
export function loginPath(): string {
  return isNative() ? '/login' : LOGIN_PATH
}

function redirectToLogin(): void {
  if (typeof window === 'undefined') return
  const to = loginPath()
  const { pathname } = window.location
  if (pathname === to || pathname.endsWith('/login')) return
  window.location.replace(to)
}

/** COLA 信封失败 → ApiError（errMessage/message/detail 取首个非空文案） */
function apiFail(
  body: (ColaEnvelope & Record<string, unknown>) | null,
  fallback: string,
  status?: number,
): ApiError {
  const msg = [body?.errMessage, body?.message, body?.detail].find(
    (v): v is string => typeof v === 'string' && v.length > 0,
  ) ?? fallback
  const code = typeof body?.errCode === 'string' ? body.errCode : ''
  // M95：无 errCode 的 5xx 是 Spring 兜底体（M92 脱敏后只有
  // {timestamp,status,error,path} 四键，没有可展示的文案）。此时 fallback
  // 「500 Internal Server Error」对用户毫无意义——给一句人话，并明确是
  // 服务端问题（不是用户操作错了），避免用户反复重试同一个请求。
  if (!code && status != null && status >= 500) {
    return new ApiError('服务端处理失败（已记录），请稍后重试或联系管理员', code, status)
  }
  return new ApiError(msg, code, status ?? null)
}

async function readJson(res: Response): Promise<(ColaEnvelope & Record<string, unknown>) | null> {
  try {
    return (await res.json()) as ColaEnvelope & Record<string, unknown>
  } catch {
    return null
  }
}

/** Convert a non-success streaming response with the same COLA/status contract as JSON requests. */
export async function streamingResponseFailure(response: Response, fallback: string): Promise<ApiError> {
  return apiFail(await readJson(response), fallback, response.status)
}

/** POST /api/auth/token/refresh（票 01 冻结契约）：独立 raw fetch，不回流 request() 防 401 递归 */
async function postTokenRefresh(
  apiBase: string,
  refreshToken: string,
  deviceId: string,
): Promise<TokenPair | null> {
  try {
    const res = await fetch(joinApiBase(apiBase, '/api/auth/token/refresh'), {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
      body: JSON.stringify({ device_id: deviceId, refresh_token: refreshToken }),
    })
    if (res.status !== 200) return null
    return parseTokenPair(await res.json())
  } catch {
    return null
  }
}

type SessionSnapshot = {
  native: boolean
  apiBase: string
  generation: number
  tokens: ReturnType<typeof getTokens>
}

type RefreshCommit = { tokens: TokenPair; session: SessionSnapshot }
const refreshesInFlight = new Map<string, Promise<RefreshCommit | null>>()

function captureSession(native: boolean, apiBase: string): SessionSnapshot {
  return {
    native,
    apiBase,
    generation: getSessionGeneration(),
    tokens: native ? getTokens() : null,
  }
}

/** Compare server, generation and original token identity before any async result can mutate auth state. */
function isSameSession(session: SessionSnapshot): boolean {
  const native = isNative()
  return native === session.native
    && (native ? getApiBase() : '') === session.apiBase
    && getSessionGeneration() === session.generation
}

function isSessionCurrent(session: SessionSnapshot): boolean {
  if (!isSameSession(session)) return false
  const tokens = session.native ? getTokens() : null
  return tokens?.accessToken === session.tokens?.accessToken
    && tokens?.refreshToken === session.tokens?.refreshToken
    && tokens?.deviceId === session.tokens?.deviceId
}

function refreshSession(session: SessionSnapshot): Promise<RefreshCommit | null> {
  const tokens = session.tokens
  if (!session.native || !hasRefreshToken(tokens)) return Promise.resolve(null)
  const key = JSON.stringify([
    session.apiBase,
    session.generation,
    tokens.accessToken,
    tokens.refreshToken,
    tokens.deviceId,
  ])
  const existing = refreshesInFlight.get(key)
  if (existing) return existing

  const pending = (async (): Promise<RefreshCommit | null> => {
    const refreshed = await postTokenRefresh(session.apiBase, tokens.refreshToken, tokens.deviceId)
    if (!refreshed || !isSessionCurrent(session)) return null
    setRefreshedTokens(refreshed.access_token, refreshed.refresh_token)
    return { tokens: refreshed, session: captureSession(true, session.apiBase) }
  })()
  let tracked: Promise<RefreshCommit | null>
  tracked = pending.finally(() => {
    if (refreshesInFlight.get(key) === tracked) refreshesInFlight.delete(key)
  })
  refreshesInFlight.set(key, tracked)
  return tracked
}

/** Raw NDJSON transport: shares native auth/refresh semantics without consuming the response body. */
export async function rawStreamingFetch(path: string, init?: RequestInit): Promise<Response> {
  const native = isNative()
  const apiBase = native ? getApiBase() : ''
  if (native && apiBase === '') throw new ApiNoEndpointError()
  const apiPath = path.startsWith('/api') ? path : `/api${path.startsWith('/') ? path : `/${path}`}`
  const url = native ? joinApiBase(apiBase, apiPath) : apiPath
  const headers = new Headers(init?.headers)
  const tokens = native ? getTokens() : null
  if (native && tokens?.accessToken) headers.set('Authorization', `Bearer ${tokens.accessToken}`)
  const doFetch = (accessToken?: string) => {
    const requestHeaders = new Headers(headers)
    if (accessToken) requestHeaders.set('Authorization', `Bearer ${accessToken}`)
    init?.signal?.throwIfAborted()
    return waitWithSignal(fetch(url, { ...init, credentials: 'same-origin', headers: requestHeaders }), init?.signal)
  }
  let session = captureSession(native, apiBase)
  let res = await doFetch()

  if (res.status === 401 && native && hasRefreshToken(tokens) && !isTokenAuthPath(path)
    && isSameSession(session)) {
    const current = captureSession(native, apiBase)
    if (!isSessionCurrent(session) && current.tokens?.accessToken) {
      session = current
      res = await doFetch(current.tokens.accessToken)
    } else {
      const refreshed = await waitWithSignal(refreshSession(session), init?.signal)
      if (refreshed && isSessionCurrent(refreshed.session)) {
        session = refreshed.session
        res = await doFetch(refreshed.tokens.access_token)
      }
    }
  }

  if (!isSameSession(session)) {
    throw new ApiError('会话已变更，请重试', 'SESSION-CHANGED', res.status)
  }
  if (res.status === 401) {
    if (native && isSessionCurrent(session) && !isTokenAuthPath(path)) {
      clearTokens()
      session = captureSession(native, apiBase)
    }
    if (isSessionCurrent(session)) redirectToLogin()
  }
  guardedResponseSessions.set(res, () => isSameSession(session))
  guardedResponseSignals.set(res, init?.signal ?? undefined)
  return res
}

const guardedResponseSessions = new WeakMap<Response, () => boolean>()
const guardedResponseSignals = new WeakMap<Response, AbortSignal | undefined>()

/** Abort a caller's wait, not the shared refresh used by other requests. */
function waitWithSignal<T>(pending: Promise<T>, signal?: AbortSignal | null): Promise<T> {
  if (!signal) return pending
  signal.throwIfAborted()
  return new Promise<T>((resolve, reject) => {
    const abort = () => reject(signal.reason ?? new DOMException('Aborted', 'AbortError'))
    signal.addEventListener('abort', abort, { once: true })
    pending.then(
      value => {
        signal.removeEventListener('abort', abort)
        resolve(value)
      },
      error => {
        signal.removeEventListener('abort', abort)
        reject(error)
      },
    )
  })
}

export function assertStreamingResponseCurrent(response: Response): void {
  if (guardedResponseSessions.get(response)?.() === false) {
    throw new ApiError('会话已变更，请重试', 'SESSION-CHANGED', response.status)
  }
}

const assertGuardedResponseCurrent = assertStreamingResponseCurrent

/** Shared incremental NDJSON reader; does not buffer the response or decode across chunk boundaries incorrectly. */
export async function* readNdjsonStream<T>(
  res: Response,
  parseLine: (line: string) => T | null,
): AsyncGenerator<T> {
  if (!res.body) throw new Error('响应无 body')
  const reader = res.body.getReader()
  const signal = guardedResponseSignals.get(res)
  const decoder = new TextDecoder()
  let buf = ''
  let complete = false
  try {
    for (;;) {
      signal?.throwIfAborted()
      assertGuardedResponseCurrent(res)
      const { done, value } = await waitWithSignal(reader.read(), signal)
      assertGuardedResponseCurrent(res)
      if (done) {
        complete = true
        break
      }
      buf += decoder.decode(value, { stream: true })
      const lines = buf.split('\n')
      buf = lines.pop() ?? ''
      for (const line of lines) {
        signal?.throwIfAborted()
        assertGuardedResponseCurrent(res)
        const event = parseLine(line)
        if (event !== null) yield event
      }
    }
    buf += decoder.decode()
    if (buf.trim()) {
      assertGuardedResponseCurrent(res)
      const event = parseLine(buf)
      if (event !== null) yield event
    }
  } finally {
    if (!complete) {
      try { await reader.cancel() } catch { /* reader may already be errored or cancelled */ }
    }
    reader.releaseLock()
  }
}

export async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const native = isNative()
  const apiBase = native ? getApiBase() : ''
  if (native && apiBase === '') throw new ApiNoEndpointError()
  // /api 前缀规则两模式统一（M10b 真机修复：native 分支此前丢前缀 → 全部调用 401）
  const apiPath = path.startsWith('/api') ? path : `/api${path.startsWith('/') ? path : `/${path}`}`
  const url = native ? joinApiBase(apiBase, apiPath) : apiPath

  const headers: Record<string, string> = { Accept: 'application/json' }
  if (typeof init?.body === 'string') headers['Content-Type'] = 'application/json'
  const tokens = native ? getTokens() : null
  if (native && tokens?.accessToken) headers.Authorization = `Bearer ${tokens.accessToken}`
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const doFetch = (hs: Record<string, string>) =>
    fetch(url, { ...init, credentials: 'same-origin', headers: hs })
  let session = captureSession(native, apiBase)
  let res = await doFetch(headers)

  // 401 且原生持 refresh：同一会话共用 refresh；身份变化的旧响应不再刷新/重放
  if (res.status === 401 && native && hasRefreshToken(tokens) && !isTokenAuthPath(path)
    && isSameSession(session)) {
    // 初始 401 晚于同会话的刷新返回：直接复用已轮换凭据，不二次使用旧 refresh。
    const current = captureSession(native, apiBase)
    if (!isSessionCurrent(session) && current.tokens?.accessToken) {
      session = current
      res = await doFetch({ ...headers, Authorization: `Bearer ${current.tokens.accessToken}` })
    } else {
      const refreshed = await refreshSession(session)
      if (refreshed && isSessionCurrent(refreshed.session)) {
        session = refreshed.session
        res = await doFetch({ ...headers, Authorization: `Bearer ${refreshed.tokens.access_token}` })
      }
    }
  }

  // 401 的清 token 与跳转都必须属于当前会话；旧请求只报错，不触碰新会话。
  if (res.status === 401) {
    if (native && isSessionCurrent(session)) {
      // refresh 失败或重放仍 401 → 清 token；token 登录/刷新端点透出信封错误（本就在登录页）
      clearTokens()
      session = captureSession(native, apiBase)
      if (isTokenAuthPath(path)) throw apiFail(await readJson(res), `${res.status} ${res.statusText}`, res.status)
    }
    if (isSessionCurrent(session)) redirectToLogin()
    throw new ApiError('未登录或会话已过期', 'UNAUTHORIZED', res.status)
  }

  const body = await readJson(res)
  // fetch 与 JSON 解析均可能跨越登出/换号/切服；旧数据不得进入新会话缓存。
  // 此处只比会话 generation + server，不比 access/refresh：同会话凭据轮换仍有效。
  // token login 的 setTokens 在调用方收到结果后执行，不会误拒正常登录响应。
  if (!isSameSession(session)) {
    throw new ApiError('会话已变更，请重试', 'SESSION-CHANGED', res.status)
  }
  const fail = (fallback: string): ApiError => apiFail(body, fallback, res.status)
  if (!res.ok) throw fail(`${res.status} ${res.statusText}`)
  // COLA success=false（HTTP 200 携带业务失败）分支
  if (body && body.success === false) throw fail('业务处理失败')
  // COLA SingleResponse 成功信封 → 解包 data；裸投影（无 success 字段）原样返回
  if (body && body.success === true && 'data' in body) return body.data as T
  return body as T
}

export function apiGet<T>(path: string, init?: RequestInit): Promise<T> {
  return request<T>(path, { ...init, method: 'GET' })
}

/** body 为对象时序列化为 JSON；string 时透传（调用方自管 Content-Type） */
export function apiPost<T>(path: string, body?: unknown, init?: RequestInit): Promise<T> {
  return request<T>(path, {
    ...init,
    method: 'POST',
    body: body === undefined ? init?.body : typeof body === 'string' ? body : JSON.stringify(body),
  })
}

/** PUT 语义同 apiPost（body 序列化规则一致） */
export function apiPut<T>(path: string, body?: unknown, init?: RequestInit): Promise<T> {
  return request<T>(path, {
    ...init,
    method: 'PUT',
    body: body === undefined ? init?.body : typeof body === 'string' ? body : JSON.stringify(body),
  })
}

/** DELETE 语义同 apiGet（无 body） */
export function apiDelete<T>(path: string, init?: RequestInit): Promise<T> {
  return request<T>(path, { ...init, method: 'DELETE' })
}
