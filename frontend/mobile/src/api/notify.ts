import { apiDelete, apiGet, apiPut, apiPost } from './client'

// 通知路由/渠道 API（M15-P3 票）：告警触达的移动面。
//
// 边界（设计纪要「不做」）：渠道 CRUD 含 webhook 密钥/邮箱凭据（config+secret_ref）
// ——密钥管理归桌面，移动端只读列表 + 发送测试（secret 不回显，VO 只有
// has_secret 标志）；路由（MONITOR_HIT 行）可编辑——渠道集合 + 节流 +
// 免打扰时段不含敏感信息。

/** 通知渠道行（GET /channels/list 只读投影；config 桌面端已脱敏为文本） */
export interface NotifyChannel {
  id: number
  name: string
  channel_type: string
  config: string | null
  enabled: boolean
  has_secret: boolean
  updated_at: string | null
}

/** 通知路由行（event_type → 渠道集合 + 节流 + 免打扰） */
export interface NotifyRoute {
  event_type: string
  channel_ids: number[]
  throttle_sec: number
  quiet_start: string | null
  quiet_end: string | null
  enabled: boolean
  updated_at: string | null
}

/** 路由保存体（NotifyRouteCmd 同形 snake_case） */
export interface NotifyRoutePut {
  event_type: string
  channel_ids: number[]
  throttle_sec: number
  quiet_start: string | null
  quiet_end: string | null
  enabled: boolean
}

/** 渠道测试结果（TestResult：解密 secret → 网关直投，绕路由/节流/免打扰） */
export interface NotifyChannelTestResult {
  ok: boolean
  message?: string | null
}

export const notifyApi = {
  /** 渠道列表（只读；CRUD 归桌面） */
  channels: () => apiGet<NotifyChannel[]>('/settings/notify/channels/list'),
  /** 渠道发送测试（失败 ok=false 不抛 500——结果如实展示） */
  testChannel: (id: number) =>
    apiPost<NotifyChannelTestResult>(`/settings/notify/channels/${id}/test`),
  /** 本人全部路由行 */
  routes: () => apiGet<NotifyRoute[]>('/settings/notify/routes/list'),
  /** 保存路由（upsert；MONITOR_HIT 为告警外推入口） */
  putRoute: (body: NotifyRoutePut) =>
    apiPut<NotifyRoute>('/settings/notify/routes', body),
  /**
   * 删除路由（M111）。此前只有 PUT/list——保存后**没有撤销入口**（清空渠道集合
   * 会被 NOTIFY-006 拒），配置面只能加不能减。不存在 → 404 NOTIFY-007（调用方
   * 视作「已删过」，与重复删同义）。
   */
  deleteRoute: (eventType: string) =>
    apiDelete<void>(`/settings/notify/routes/${encodeURIComponent(eventType)}`),
}
