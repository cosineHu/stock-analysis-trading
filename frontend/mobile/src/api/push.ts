// Web Push API（票 08）：VAPID 公钥下发 / 浏览器订阅落库 / 设备清单 / 测试推送。
// SW 侧（public/push-sw.js）消费 push/notificationclick；本模块只管订阅生命周期。
import { apiGet, apiPost } from './client'

export interface PushSubscriptionVO {
  id: number
  endpoint: string
  /** M110：后端契约键改 snake（此前 wire 出 createdAt，移动端读同名字段是巧合而非契约） */
  created_at: string
}

export interface PushTestVO {
  total: number
  ok: number
  failed: number
}

export const pushApi = {
  /** VAPID 公钥（未配置 = 空串 → 页面隐藏订阅入口） */
  vapidPublic: () => apiGet<string>('/settings/push/vapid-public'),

  /** 当前用户已订阅设备（密钥不回显） */
  list: () => apiGet<PushSubscriptionVO[]>('/settings/push/subscriptions'),

  /** 测试推送：向本人全部设备各推一条，扇出小结 */
  test: () => apiPost<PushTestVO>('/settings/push/test'),
}

/** base64url → Uint8Array（applicationServerKey 要求；标准 b64u 含 padding 变体兼容） */
export function urlBase64ToUint8Array(base64Url: string): Uint8Array<ArrayBuffer> {
  const padding = '='.repeat((4 - (base64Url.length % 4)) % 4)
  const base64 = (base64Url + padding).replace(/-/g, '+').replace(/_/g, '/')
  const raw = atob(base64)
  const buffer = new ArrayBuffer(raw.length)
  const output = new Uint8Array(buffer)
  for (let i = 0; i < raw.length; i++) output[i] = raw.charCodeAt(i)
  return output
}

/**
 * 浏览器订阅（真实 PushSubscription）：
 * ① Notification.requestPermission（denied → 抛错，页面提示去系统设置开权限）；
 * ② SW registration 既有订阅直接复用（endpoint 未变不重复向推送服务注册）；
 * ③ 否则向浏览器推送服务订阅（applicationServerKey = VAPID 公钥）；
 * ④ endpoint/keys 落库（幂等 upsert）。
 */
export async function subscribeBrowserPush(vapidPublicKey: string): Promise<PushSubscriptionVO> {
  if (typeof Notification === 'undefined' || !('serviceWorker' in navigator) || !('PushManager' in window)) {
    throw new Error('当前浏览器不支持 Web Push（需 Service Worker + Push API）')
  }
  if (Notification.permission === 'denied') {
    throw new Error('通知权限已被拒绝：请在浏览器/系统设置中允许本站通知后重试')
  }
  const permission = await Notification.requestPermission()
  if (permission !== 'granted') {
    throw new Error('未授予通知权限，订阅取消')
  }
  // 主 SW（vite-plugin-pwa 生成 /m/sw.js，已 importScripts push 消费片段）；
  // push-sw.js 本身是片段不可单独 register（scope 会被目录限制在 /m/push-sw.js）
  const registration = await navigator.serviceWorker.ready
  let subscription = await registration.pushManager.getSubscription()
  if (!subscription) {
    subscription = await registration.pushManager.subscribe({
      userVisibleOnly: true,
      applicationServerKey: urlBase64ToUint8Array(vapidPublicKey),
    })
  }
  const json = subscription.toJSON()
  return apiPost<PushSubscriptionVO>('/settings/push/subscribe', {
    endpoint: json.endpoint,
    keys: {
      p256dh: (json.keys as Record<string, string>)?.p256dh ?? '',
      auth: (json.keys as Record<string, string>)?.auth ?? '',
    },
  })
}
