import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { BrowserRouter } from 'react-router-dom'
import { registerSW } from 'virtual:pwa-register'
import { scheduleDeviceRegistration, APP_VERSION } from './api/jpush'
import { appVersionApi, needsUpgrade } from './api/appVersion'
import { isNative } from './api/native'
import 'antd-mobile/es/global'
import 'antd-mobile/es/global/theme-dark.css'
import './index.css'
import App from './App.tsx'

// 深色为默认（spec Q4，常驻不随系统切换）：
//  - html.dark → Tailwind dark variant（index.html 已静态声明，此处兜底）
//  - html[data-prefers-color-scheme='dark'] → antd-mobile dark CSS vars
document.documentElement.classList.add('dark')
document.documentElement.setAttribute('data-prefers-color-scheme', 'dark')

// PWA Service Worker（registerType autoUpdate，见 vite.config.ts）；
// 原生壳不注册（cap:sync 以 --base=/ 构建，SW 归 Web PWA 专管）
if (!isNative()) {
  registerSW({ immediate: true })
} else {
  // M10b：原生壳启动即调度极光设备注册（10s/60s 两点重试；未登录时由 LoginPage 再调度一轮）
  scheduleDeviceRegistration()
  // M99：版本协商（M10a 票02 的消费端）——低于服务端 min_version 时提示升级。
  // 只对原生壳有意义：Web PWA 走 workbox autoUpdate，不存在「留在旧版本」。
  void checkAppVersion()
}

/**
 * M99 版本协商：低于服务端 `min_version` 时提示升级（原生壳专用）。
 *
 * <p>失败静默——版本协商是增强面，网络抖动不该在启动期弹错误打断用户；
 * 下次启动会重试（无持久化状态，语义最简）。
 */
async function checkAppVersion(): Promise<void> {
  try {
    const info = await appVersionApi.minVersion()
    if (needsUpgrade(APP_VERSION, info.min_version)) {
      const { Dialog } = await import('antd-mobile')
      void Dialog.alert({
        title: '需要更新',
        content: `当前版本 ${APP_VERSION} 低于最低要求 ${info.min_version}，请前往应用商店更新后使用。`,
        confirmText: '知道了',
      })
    }
  } catch {
    // 静默：协商失败不阻断启动
  }
}

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      retry: 1,
      refetchOnWindowFocus: false,
      staleTime: 15_000,
    },
  },
})

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      {/* spec Q2：同域 /m/ 路径下托管，basename 与 vite base 保持一致；
          原生壳由 Capacitor 本地服务在根路径（https://localhost/）托管 dist，basename='/' */}
      <BrowserRouter basename={isNative() ? '/' : '/m/'}>
        <App />
      </BrowserRouter>
    </QueryClientProvider>
  </StrictMode>,
)
