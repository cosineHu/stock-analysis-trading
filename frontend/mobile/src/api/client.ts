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

export class ApiError extends Error {
  /** COLA errCode（如 USER-LOGIN-FAIL）；HTTP 层错误无码时为空串 */
  readonly code: string

  constructor(message: string, code = '') {
    super(message)
    this.name = 'ApiError'
    this.code = code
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

/** 统一登录页路径（vite base + router basename = /m/） */
export const LOGIN_PATH = '/m/login'

function redirectToLogin(): void {
  if (typeof window === 'undefined') return
  const { pathname } = window.location
  if (pathname === LOGIN_PATH || pathname.endsWith('/login')) return
  window.location.replace(LOGIN_PATH)
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const url = path.startsWith('/api') ? path : `/api${path.startsWith('/') ? path : `/${path}`}`
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (typeof init?.body === 'string') headers['Content-Type'] = 'application/json'
  Object.assign(headers, (init?.headers ?? {}) as Record<string, string>)
  const res = await fetch(url, { ...init, credentials: 'same-origin', headers })

  // 401 统一跳登录（登录页自身除外，避免死循环；抛错交由调用方渲染）
  if (res.status === 401) {
    redirectToLogin()
    throw new ApiError('未登录或会话已过期', 'UNAUTHORIZED')
  }

  let body: (ColaEnvelope & Record<string, unknown>) | null = null
  try {
    body = await res.json()
  } catch {
    /* 非 JSON 响应体：走下方 HTTP 状态分支 */
  }
  const fail = (fallback: string): ApiError => {
    const msg = [body?.errMessage, body?.message, body?.detail]
      .find(v => typeof v === 'string' && v.length > 0) ?? fallback
    return new ApiError(msg, typeof body?.errCode === 'string' ? body.errCode : '')
  }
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
