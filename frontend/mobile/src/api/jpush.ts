// 极光推送设备注册（M10b）——仅原生（Capacitor Android 壳）生效。
//  - 原生侧 com.cosine.workbench.push.JPushPlugin（@CapacitorPlugin(name="JPush")）：
//    load() 时 JPushInterface.init，getRegistrationId 返回 { value: rid }（空串=未就绪）；
//  - 本模块职责：取 rid + 登录态判定 → POST /api/devices/register 上报
//    { platform:"android", channel:"jpush", token:rid, app_version }（幂等 upsert，后端
//    按 user+platform+channel 去重）；fetch 经 client.ts 走 apiBase + Bearer；
//  - rid 异步注册非即时、用户可能未登录 → 启动 10s/60s 两点重试，登录成功后再调度一轮；
//  - rid 为设备敏感标识：仅随注册报文上行，不打日志、不落 localStorage。
import { registerPlugin } from '@capacitor/core'
import { apiPost } from './client'
import { getTokens, isNative } from './native'

/** 随设备注册上报的版本号（展示/排障用）；与 package.json version 手工同步 */
export const APP_VERSION = '0.0.0'

/** 原生 JPushPlugin 的 TS 形状（仅声明用到的方法） */
interface JPushPluginShape {
  getRegistrationId(): Promise<{ value: string }>
}

const JPush = registerPlugin<JPushPluginShape>('JPush')

/** 取极光 registration id；非原生/插件异常/未就绪一律返回空串 */
export async function getRegistrationId(): Promise<string> {
  if (!isNative()) return ''
  try {
    const { value } = await JPush.getRegistrationId()
    return typeof value === 'string' ? value : ''
  } catch {
    return ''
  }
}

/**
 * 已登录且 rid 就绪则上报设备注册；返回是否完成上报。
 * 失败路径均静默（false）：未登录 → 登录后由 LoginPage 重调度；rid 未就绪/网络失败 → 下个调度点重试。
 */
export async function registerDeviceIfReady(): Promise<boolean> {
  if (!isNative()) return false
  const tokens = getTokens()
  if (!tokens || tokens.accessToken === '') return false
  const rid = await getRegistrationId()
  if (rid === '') return false
  try {
    await apiPost('/api/devices/register', {
      platform: 'android',
      channel: 'jpush',
      token: rid,
      app_version: APP_VERSION,
    })
    return true
  } catch {
    return false
  }
}

/** 一轮调度：10s / 60s 两个重试点（rid 异步注册 + 登录态具备的兜底） */
export function scheduleDeviceRegistration(): void {
  setTimeout(() => void registerDeviceIfReady(), 10_000)
  setTimeout(() => void registerDeviceIfReady(), 60_000)
}
