// 原生（Capacitor Android WebView）环境专用逻辑 —— M10a 票03。
//  - 平台探测 isNative()（Capacitor.isNativePlatform()）
//  - API 地址配置：localStorage 'app.api_base'，原生环境 fetch 走绝对地址（默认空 → 启动引导输入）
//  - token 存取：access/refresh 存 localStorage；device_id 持久随机 id（不随登出清除——
//    设备身份与会话解耦，重新登录仍报同一设备）
//
// 组织方式（票 03 验收约定）：mobile 无测试框架，解析/校验/拼装等逻辑全部收敛为**纯函数**
// （normalizeApiBase/isValidApiBase/joinApiBase/isTokenAuthPath/hasRefreshToken/parseTokenPair/
//   newDeviceId/parseDeviceName），localStorage/Capacitor 副作用只集中在少数 get/set 薄壳，
// 以纯函数形态留下可测面；门禁 = tsc -b + vite build 绿。
import { Capacitor } from '@capacitor/core'

export const API_BASE_KEY = 'app.api_base'
export const TOKEN_ACCESS_KEY = 'app.token.access'
export const TOKEN_REFRESH_KEY = 'app.token.refresh'
export const DEVICE_ID_KEY = 'app.device_id'

// 会话身份变更代数：阻止异步旧请求在 logout、切服或重新登录后写回旧凭据。
let sessionGeneration = 0

export function getSessionGeneration(): number {
  return sessionGeneration
}

/** Cookie 认证也会改变会话身份；与 token 登录/清除共用同一代数。 */
export function markSessionChanged(): void {
  sessionGeneration++
}

/** token 登录/刷新响应（冻结契约，票 01）：{access_token, refresh_token, token_type, expires_in, device_id} */
export interface TokenPair {
  access_token: string
  refresh_token: string
  token_type?: string
  expires_in?: number
  device_id?: string
}

/** 本机令牌袋（getTokens 投影；deviceId 来自持久 key，非会话态） */
export interface StoredTokens {
  accessToken: string
  refreshToken: string
  deviceId: string
}

// ------------------------------------------------------------ 平台探测

export function isNative(): boolean {
  return Capacitor.isNativePlatform()
}

// ------------------------------------------------------------ 纯函数（可测面）

/** 去首尾空白 + 去尾部斜杠（'http://x:8080/' → 'http://x:8080'） */
export function normalizeApiBase(raw: string): string {
  return raw.trim().replace(/\/+$/, '')
}

/** 空 = 未配置（合法，启动引导输入）；非空必须是 http(s) 绝对地址 */
export function isValidApiBase(raw: string): boolean {
  const v = normalizeApiBase(raw)
  if (v === '') return true
  try {
    const u = new URL(v)
    return u.protocol === 'http:' || u.protocol === 'https:'
  } catch {
    return false
  }
}

/** base + path 拼接（base 已 normalize；path 补全首个 '/'） */
export function joinApiBase(base: string, path: string): string {
  return normalizeApiBase(base) + (path.startsWith('/') ? path : `/${path}`)
}

/** token 端点族判定：登录/刷新自身 401 不做自动 refresh（防环），登录 401 直接透出信封错误 */
export function isTokenAuthPath(path: string): boolean {
  return path.startsWith('/api/auth/token/login') || path.startsWith('/api/auth/token/refresh')
}

/** 持有可用 refresh（非空）方可走 401 → 刷新 → 重放分支 */
export function hasRefreshToken(tokens: StoredTokens | null): tokens is StoredTokens {
  return tokens !== null && tokens.refreshToken !== ''
}

/** 持久随机设备 id（无 @capacitor/device 插件时的降级；crypto.randomUUID 优先） */
export function newDeviceId(): string {
  const c = globalThis.crypto
  if (c && typeof c.randomUUID === 'function') return c.randomUUID()
  return `dev-${Math.random().toString(36).slice(2)}${Date.now().toString(36)}`
}

/** UA 摘要作 device_name（如 'Android 14 · SM-S918B'）；解析失败回退 UA 截断 */
export function parseDeviceName(ua: string): string {
  const android = /Android\s+([\d.]+)[;)]\s*([^;)]+?)(?:\s+Build|\))/i.exec(ua)
  if (android) {
    const model = android[2]?.trim()
    return model ? `Android ${android[1]} · ${model}` : `Android ${android[1]}`
  }
  const ios = /iPhone OS ([\d_]+)/.exec(ua)
  if (ios) return `iOS ${ios[1].replace(/_/g, '.')}`
  const desktop = /\(([^)]+)\)/.exec(ua)
  return (desktop?.[1] ?? ua).slice(0, 60) || '未知设备'
}

/** 校验登录/刷新响应形状（票 01 冻结契约）；不符返回 null 由调用方报格式错误 */
export function parseTokenPair(body: unknown): TokenPair | null {
  if (typeof body !== 'object' || body === null) return null
  const b = body as Record<string, unknown>
  if (typeof b.access_token !== 'string' || b.access_token === '') return null
  if (typeof b.refresh_token !== 'string' || b.refresh_token === '') return null
  const pair: TokenPair = { access_token: b.access_token, refresh_token: b.refresh_token }
  if (typeof b.token_type === 'string') pair.token_type = b.token_type
  if (typeof b.expires_in === 'number') pair.expires_in = b.expires_in
  if (typeof b.device_id === 'string') pair.device_id = b.device_id
  return pair
}

// ------------------------------------------------------------ localStorage 薄壳

function lsGet(key: string): string {
  if (typeof window === 'undefined') return ''
  try {
    return window.localStorage.getItem(key) ?? ''
  } catch {
    return ''
  }
}

function lsSet(key: string, value: string): void {
  if (typeof window === 'undefined') return
  try {
    window.localStorage.setItem(key, value)
  } catch {
    /* 隐私模式等存储不可用：静默（下次启动重新配置） */
  }
}

function lsRemove(key: string): void {
  if (typeof window === 'undefined') return
  try {
    window.localStorage.removeItem(key)
  } catch {
    /* 同上 */
  }
}

// ------------------------------------------------------------ API 地址（原生环境专用）

/** 已配置并 normalize 过的 API 地址；'' = 未配置（原生 request() 将抛 ApiNoEndpointError） */
export function getApiBase(): string {
  return normalizeApiBase(lsGet(API_BASE_KEY))
}

/** 校验 + 归一 + 落库，返回实际存储值；非法输入抛错（调用方应先用 isValidApiBase 预检） */
export function setApiBase(raw: string): string {
  const v = normalizeApiBase(raw)
  if (!isValidApiBase(v) || v === '') {
    throw new Error('API 地址须为 http:// 或 https:// 开头的完整地址')
  }
  lsSet(API_BASE_KEY, v)
  sessionGeneration++
  return v
}

export function clearApiBase(): void {
  lsRemove(API_BASE_KEY)
  sessionGeneration++
}

// ------------------------------------------------------------ token 存取（原生环境专用）

export function getTokens(): StoredTokens | null {
  const accessToken = lsGet(TOKEN_ACCESS_KEY)
  const refreshToken = lsGet(TOKEN_REFRESH_KEY)
  if (accessToken === '' && refreshToken === '') return null
  return { accessToken, refreshToken, deviceId: getOrCreateDeviceId() }
}

export function setTokens(accessToken: string, refreshToken: string): void {
  lsSet(TOKEN_ACCESS_KEY, accessToken)
  lsSet(TOKEN_REFRESH_KEY, refreshToken)
  sessionGeneration++
}

/** 轮换凭据但保持会话 generation，令同一会话的并发旧请求可加入新凭据链。 */
export function setRefreshedTokens(accessToken: string, refreshToken: string): void {
  lsSet(TOKEN_ACCESS_KEY, accessToken)
  lsSet(TOKEN_REFRESH_KEY, refreshToken)
}

/** 清会话（access/refresh）；device_id 持久保留——同一设备重新登录不换身份 */
export function clearTokens(): void {
  lsRemove(TOKEN_ACCESS_KEY)
  lsRemove(TOKEN_REFRESH_KEY)
  sessionGeneration++
}

/** 读持久设备 id，无则生成并落库（登录报文 device_id 取此值） */
export function getOrCreateDeviceId(): string {
  const existing = lsGet(DEVICE_ID_KEY)
  if (existing !== '') return existing
  const id = newDeviceId()
  lsSet(DEVICE_ID_KEY, id)
  return id
}
