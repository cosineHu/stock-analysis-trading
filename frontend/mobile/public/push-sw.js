// Web Push SW 片段（票 08）：经 vite-plugin-pwa workbox.importScripts 挂进
// generateSW 产物（sw.js 顶部 importScripts('/m/push-sw.js')，共享同一 SW 全局
// 作用域——一个 scope 只能有一个 SW，push 事件监听必须住在主 SW 里）。
//
// 契约（后端 PushDispatch/push-sw 同形 payload）：{title, message, eventType}。
// aes128gcm 解密由浏览器推送服务完成，此处 e.data 已是明文。

// 诊断留证（票 08）：最近一条收到的推送原文写入 Cache（toast 消失后仍可查，
// 证明 WNS→SW push 事件→解密→处理器全链走通）。只留最近一条。
function logPush(payloadText) {
  if (!self.caches) return Promise.resolve()
  return self.caches.open('push-log-v1').then(function (cache) {
    return cache.put('/m/__last-push', new Response(payloadText, {
      headers: { 'x-received-at': new Date().toISOString() },
    }))
  }).catch(function () { /* 诊断面失败不影响通知 */ })
}

// eventType → /m/ 深链（SYSTEM 落首页；新增事件类型时回落首页）
function deepLink(eventType) {
  switch (eventType) {
    case 'MONITOR_HIT':
    case 'ABNORMAL':
      return '/m/alerts'
    case 'REPORT_READY':
      return '/m/daily'
    case 'BACKTEST_DONE':
      return '/m/track'
    default:
      return '/m/'
  }
}

self.addEventListener('push', function (event) {
  if (!event.data) return
  var title = '量化工作台'
  var body = ''
  var eventType = 'SYSTEM'
  var raw = null
  try {
    var data = event.data.json()
    if (data && typeof data.title === 'string') title = data.title
    if (data && typeof data.message === 'string') body = data.message
    if (data && typeof data.eventType === 'string') eventType = data.eventType
  } catch (e) {
    // 非 JSON（纯文本）面：整段当正文
    body = event.data.text()
  }
  raw = event.data.text()
  // 诊断日志独立 waitUntil：显示链（OS 侧通知开关/勿扰）失败不拖垮留证
  event.waitUntil(logPush(raw).catch(function () {}))
  event.waitUntil(
    self.registration.showNotification(title, {
      body: body,
      icon: '/m/pwa-192x192.png',
      badge: '/m/pwa-192x192.png',
      lang: 'zh-CN',
      tag: 'stock-' + eventType, // 同类事件覆盖（通知栏不堆积）
      data: { path: deepLink(eventType) },
    }).catch(function (e) {
      // OS 压制显示时 showNotification 可能拒绝：落日志便于诊断，不再上抛
      return logPush('SHOW_FAILED:' + String(e))
    }),
  )
})

self.addEventListener('notificationclick', function (event) {
  event.notification.close()
  var path = (event.notification.data && event.notification.data.path) || '/m/'
  event.waitUntil(
    self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(function (clientList) {
      for (var i = 0; i < clientList.length; i++) {
        var client = clientList[i]
        if (new URL(client.url).origin === self.location.origin) {
          // 已开窗口：导航到深链并前置（比 openWindow 少一个上下文）
          return client.navigate(path).then(function (c) {
            return c && 'focus' in c ? c.focus() : undefined
          })
        }
      }
      return self.clients.openWindow(path)
    }),
  )
})
