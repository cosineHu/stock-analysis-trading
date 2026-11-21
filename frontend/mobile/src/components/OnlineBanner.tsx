import { useEffect, useState } from 'react'
import { WifiOff } from 'lucide-react'

/**
 * 离线提示条（M48，PWA 标配）：设备断网时顶部黄条明确告知「当前离线，
 * 数据可能不可更新」，恢复联网自动消失——让用户分清「断网」与「服务故障」，
 * 而不是把每个 API 失败都当成后端坏了。
 *
 * <p>挂在 MobileShell 顶栏下（一处覆盖 31 页登录态场景；login 页无壳）。
 * 初次挂载直接读 navigator.onLine；online/offline 事件驱动，effect 清理
 * 时移除监听（无泄漏）。PWA SW 的 precache 壳页离线仍可打开——正因如此
 * 更需要这条横幅说明「页面能开但数据是旧的」。
 */
export default function OnlineBanner() {
  const [offline, setOffline] = useState(
    () => typeof navigator !== 'undefined' && navigator.onLine === false,
  )

  useEffect(() => {
    const onOffline = () => setOffline(true)
    const onOnline = () => setOffline(false)
    window.addEventListener('offline', onOffline)
    window.addEventListener('online', onOnline)
    // 事件可能在挂载间隙已发生——补一次同步读数
    setOffline(navigator.onLine === false)
    return () => {
      window.removeEventListener('offline', onOffline)
      window.removeEventListener('online', onOnline)
    }
  }, [])

  if (!offline) return null
  return (
    <div
      role="status"
      className="flex items-center gap-2 border-b border-amber-500/30 bg-amber-500/15 px-4 py-1.5 text-[11px] text-amber-400"
    >
      <WifiOff className="h-3.5 w-3.5 shrink-0" />
      <span>当前离线 · 页面数据可能不是最新，联网后自动恢复</span>
    </div>
  )
}
