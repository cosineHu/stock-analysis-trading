import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Button, List, SpinLoading, Toast } from 'antd-mobile'
import { useState } from 'react'
import { ApiError } from '../api/client'
import { pushApi, subscribeBrowserPush } from '../api/push'

// /m/settings（票 08 填实）：Web Push 订阅闭环——VAPID 公钥入口（未配置隐藏订阅
// 面）→ 权限申请 + 浏览器订阅落库 → 设备清单（密钥不回显）→ 测试推送（扇出小结）。
// SW 消费端在 public/push-sw.js（经 workbox importScripts 挂进主 SW）。

function deviceLabel(endpoint: string): string {
  // 推送服务域名做设备辨识（endpoint 本体是长随机串，不展示）
  try {
    return new URL(endpoint).host
  } catch {
    return endpoint.slice(0, 40)
  }
}

export default function SettingsPage() {
  const queryClient = useQueryClient()
  const [subscribing, setSubscribing] = useState(false)
  const [testing, setTesting] = useState(false)

  const vapidQuery = useQuery({ queryKey: ['push', 'vapid'], queryFn: pushApi.vapidPublic })
  const devicesQuery = useQuery({ queryKey: ['push', 'devices'], queryFn: pushApi.list })
  const vapid = vapidQuery.data ?? ''
  const configured = vapid !== ''
  const devices = devicesQuery.data ?? []

  const onSubscribe = async () => {
    setSubscribing(true)
    try {
      await subscribeBrowserPush(vapid)
      await queryClient.invalidateQueries({ queryKey: ['push', 'devices'] })
      Toast.show({ icon: 'success', content: '订阅成功' })
    } catch (e) {
      Toast.show({
        icon: 'fail',
        content: e instanceof ApiError ? e.message : e instanceof Error ? e.message : '订阅失败',
      })
    } finally {
      setSubscribing(false)
    }
  }

  const onTest = async () => {
    setTesting(true)
    try {
      const result = await pushApi.test()
      await queryClient.invalidateQueries({ queryKey: ['push', 'devices'] })
      if (result.ok > 0) {
        Toast.show({ icon: 'success', content: `已推送 ${result.ok}/${result.total} 台设备` })
      } else {
        Toast.show({
          icon: 'fail',
          content: result.total === 0 ? '无已订阅设备' : `全部 ${result.total} 台投递失败`,
        })
      }
    } catch (e) {
      Toast.show({
        icon: 'fail',
        content: e instanceof ApiError ? e.message : '测试推送失败',
      })
    } finally {
      setTesting(false)
    }
  }

  return (
    <div className="space-y-4">
      <section>
        <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
          通知推送（Web Push）
        </h2>
        {vapidQuery.isPending ? (
          <div className="flex items-center gap-2 px-1 py-3 text-sm text-slate-400">
            <SpinLoading style={{ '--size': '18px' }} /> 加载中…
          </div>
        ) : !configured ? (
          <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-sm text-slate-400">
            服务端未配置 VAPID 密钥（app.notify.webpush.*），推送通道关闭。
          </div>
        ) : (
          <div className="space-y-3">
            <Button
              block
              color="primary"
              size="large"
              loading={subscribing}
              onClick={() => void onSubscribe()}
            >
              {devices.length > 0 ? '刷新本机订阅' : '开启本机通知'}
            </Button>
            {devicesQuery.isPending ? (
              <div className="flex items-center gap-2 px-1 py-2 text-sm text-slate-400">
                <SpinLoading style={{ '--size': '18px' }} /> 加载中…
              </div>
            ) : devices.length === 0 ? (
              <p className="px-1 text-xs text-slate-500">
                尚无已订阅设备——点击上方按钮，允许通知后本机将出现在清单中。
              </p>
            ) : (
              <List className="rounded-xl border border-slate-800 bg-slate-900/60">
                {devices.map((d) => (
                  <List.Item
                    key={d.id}
                    description={`订阅于 ${new Date(d.createdAt).toLocaleString('zh-CN')}`}
                  >
                    <span className="text-slate-200">{deviceLabel(d.endpoint)}</span>
                  </List.Item>
                ))}
              </List>
            )}
            <Button
              block
              fill="outline"
              size="large"
              loading={testing}
              disabled={devices.length === 0}
              onClick={() => void onTest()}
            >
              推送测试消息
            </Button>
          </div>
        )}
      </section>
    </div>
  )
}
