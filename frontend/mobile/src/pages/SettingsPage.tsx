import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Button, Dialog, List, SpinLoading, Toast } from 'antd-mobile'
import { useState } from 'react'
import { ApiError } from '../api/client'
import { notifyApi } from '../api/notify'
import { pushApi, subscribeBrowserPush } from '../api/push'
import { buildMonitorRoutePut, initMonitorRouteDraft, monitorRouteLoadState, toggleMonitorRouteChannel } from '../lib/notifyRouteDraft'
import { pushDevicesState, pushVapidState } from '../lib/pushQueryState'

// /m/settings（票 08 填实 + M15-P3 告警触达区）：Web Push 订阅闭环——VAPID
// 公钥入口（未配置隐藏订阅面）→ 权限申请 + 浏览器订阅落库 → 设备清单（密钥
// 不回显）→ 测试推送（扇出小结）。SW 消费端在 public/push-sw.js（经 workbox
// importScripts 挂进主 SW）。
//
// 告警触达区（M15-P3）：MONITOR_HIT 路由编辑（渠道多选/节流/免打扰时段/启停
// ——PUT upsert）+ 渠道只读列表与发送测试。渠道 CRUD 含密钥归桌面（设计
// 纪要「不做」）；无路由行如实提示「告警仅站内可见」。

const MONITOR_EVENT = 'MONITOR_HIT'

function deviceLabel(endpoint: string): string {
  // 推送服务域名做设备辨识（endpoint 本体是长随机串，不展示）
  try {
    return new URL(endpoint).host
  } catch {
    return endpoint.slice(0, 40)
  }
}

const inputCls =
  'w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200'

/** MONITOR_HIT 路由编辑卡（有行=编辑；无行=创建入口 + 如实提示） */
function MonitorRouteCard() {
  const queryClient = useQueryClient()
  const channelsQuery = useQuery({
    queryKey: ['notify', 'channels'],
    queryFn: notifyApi.channels,
    staleTime: 60_000,
  })
  const routesQuery = useQuery({
    queryKey: ['notify', 'routes'],
    queryFn: notifyApi.routes,
    staleTime: 30_000,
  })
  const existing = (routesQuery.data ?? []).find(r => r.event_type === MONITOR_EVENT) ?? null
  const channels = channelsQuery.data ?? []

  const [draftState, setDraftState] = useState(() => initMonitorRouteDraft(null))
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState<string | null>(null)
  const [editing, setEditing] = useState(false)

  // 渲染始终使用草稿，不从校验后的请求载荷反推输入状态。
  const setDraft = (patch: Partial<typeof draftState>) =>
    setDraftState(current => ({ ...current, ...patch }))

  const beginEdit = () => {
    setDraftState(initMonitorRouteDraft(existing))
    setEditing(true)
    setErr(null)
  }

  const toggleChannel = (id: number) => setDraftState(current => toggleMonitorRouteChannel(current, id))

  const save = async () => {
    const built = buildMonitorRoutePut(draftState)
    if (built.error) {
      setErr(built.error)
      return
    }
    if (!built.body || built.body.channel_ids.length === 0) {
      setErr('至少选择一个投递渠道（无渠道请先在桌面端创建）')
      return
    }
    setBusy(true)
    setErr(null)
    try {
      await notifyApi.putRoute(built.body)
      Toast.show({ icon: 'success', content: '路由已保存' })
      await queryClient.invalidateQueries({ queryKey: ['notify', 'routes'] })
      setEditing(false)
    } catch (e) {
      setErr(e instanceof ApiError ? e.message : e instanceof Error ? e.message : '保存失败')
    } finally {
      setBusy(false)
    }
  }

  /**
   * 删除路由（M111）。此前移动端只有「保存」没有「撤销」——用户误配一条外推后
   * 只能去桌面端处理，而清空渠道集合会被 NOTIFY-006 拒（配置面只能加不能减）。
   * 404（NOTIFY-007）按「本来就没了」处理：不报错，直接刷新列表。
   */
  const remove = async () => {
    // 删除是不可逆的配置动作（重建要重填渠道/节流/免打扰）——单点即删太容易误触，
    // 走一次确认。移动端 target 390px 宽，按钮就在「保存」旁边。
    const confirmed = await Dialog.confirm({
      content: '删除后该事件的告警将不再外推，且需重新配置才能恢复。确认删除？',
      confirmText: '删除',
      cancelText: '取消',
    })
    if (!confirmed) return
    setBusy(true)
    setErr(null)
    try {
      await notifyApi.deleteRoute(MONITOR_EVENT)
      Toast.show({ icon: 'success', content: '路由已删除' })
    } catch (e) {
      // 404 = 已不存在（可能与另一端并发删过），结果一致，不打扰用户
      if (!(e instanceof ApiError && e.code === 'NOTIFY-007')) {
        setErr(e instanceof ApiError ? e.message : e instanceof Error ? e.message : '删除失败')
        setBusy(false)
        return
      }
    }
    await queryClient.invalidateQueries({ queryKey: ['notify', 'routes'] })
    setEditing(false)
    setBusy(false)
  }

  const loadState = monitorRouteLoadState({
    routesPending: routesQuery.isPending,
    channelsPending: channelsQuery.isPending,
    routesError: routesQuery.isError,
    channelsError: channelsQuery.isError,
  })

  if (loadState === 'loading') {
    return (
      <div className="flex items-center gap-2 px-1 py-3 text-sm text-slate-400">
        <SpinLoading style={{ '--size': '18px' }} /> 加载路由…
      </div>
    )
  }
  if (loadState === 'error') {
    const failures = [routesQuery.isError && '路由', channelsQuery.isError && '通知渠道']
      .filter(Boolean)
      .join('、')
    return (
      <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
        {failures}加载失败，当前配置未知；为避免覆盖已有配置，暂不可编辑或保存。
        <div className="mt-2 flex gap-2">
          {routesQuery.isError && <Button size="small" onClick={() => void routesQuery.refetch()}>重试路由</Button>}
          {channelsQuery.isError && <Button size="small" onClick={() => void channelsQuery.refetch()}>重试渠道</Button>}
        </div>
      </div>
    )
  }

  return (
    <div className="space-y-2">
      {!existing && (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-300">
          未配置监控告警外推路由——告警仅站内（SSE/历史）可见。
        </div>
      )}
      {existing && !editing && (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-xs text-slate-300">
          <div className="flex items-center justify-between">
            <span className="font-medium text-slate-200">监控告警外推</span>
            <span className={existing.enabled ? 'text-emerald-400' : 'text-slate-500'}>
              {existing.enabled ? '已启用' : '已停用'}
            </span>
          </div>
          <p className="mt-1 text-[11px] text-slate-400">
            渠道 {existing.channel_ids.length} 个 · 节流 {existing.throttle_sec}s · 免打扰{' '}
            {existing.quiet_start ?? '—'}~{existing.quiet_end ?? '—'}
          </p>
          <p className="mt-0.5 text-[10px] text-slate-600">
            更新于 {existing.updated_at ? new Date(existing.updated_at).toLocaleString('zh-CN') : '—'}
          </p>
        </div>
      )}
      {(editing || !existing) && (
        <div className="space-y-2 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
          <p className="text-[11px] font-medium text-slate-300">投递渠道</p>
          {channels.length === 0 && (
            <p className="text-[11px] text-amber-300">
              尚无通知渠道（飞书/企微/邮件/webhook）——请先在桌面端设置中创建。
            </p>
          )}
          {channels.map(c => (
            <label key={c.id} className="flex items-center gap-2 text-[11px] text-slate-300">
              <input
                type="checkbox"
                checked={draftState.channelIds.includes(c.id)}
                onChange={() => toggleChannel(c.id)}
              />
              <span>{c.name}</span>
              <span className="text-[10px] text-slate-500">
                {c.channel_type}
                {!c.enabled && '（停用）'}
              </span>
            </label>
          ))}
          <div className="grid grid-cols-3 gap-2">
            <label className="block">
              <span className="mb-1 block text-[10px] text-slate-500">节流（秒）</span>
              <input
                className={inputCls}
                inputMode="numeric"
                value={draftState.throttle}
                placeholder={String(existing?.throttle_sec ?? 0)}
                onChange={e => setDraft({ throttle: e.target.value })}
              />
            </label>
            <label className="block">
              <span className="mb-1 block text-[10px] text-slate-500">免打扰开始</span>
              <input
                type="time"
                className={inputCls}
                value={draftState.quietStart}
                onChange={e => setDraft({ quietStart: e.target.value })}
              />
            </label>
            <label className="block">
              <span className="mb-1 block text-[10px] text-slate-500">免打扰结束</span>
              <input
                type="time"
                className={inputCls}
                value={draftState.quietEnd}
                onChange={e => setDraft({ quietEnd: e.target.value })}
              />
            </label>
          </div>
          <label className="flex items-center gap-2 text-[11px] text-slate-300">
            <input type="checkbox" checked={draftState.enabled} onChange={e => setDraft({ enabled: e.target.checked })} />
            启用该路由
          </label>
          {err && (
            <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-2 text-rose-400">{err}</p>
          )}
          <div className="flex gap-2">
            <Button size="small" onClick={() => setEditing(false)} disabled={busy}>
              取消
            </Button>
            <Button size="small" color="primary" loading={busy} onClick={() => void save()}>
              保存路由
            </Button>
            {existing && (
              <Button size="small" color="danger" fill="outline" disabled={busy} onClick={() => void remove()}>
                删除路由
              </Button>
            )}
          </div>
        </div>
      )}
      {existing && !editing && (
        <div className="flex gap-2">
          <Button size="small" fill="outline" className="flex-1" onClick={beginEdit}>
            编辑路由
          </Button>
          <Button size="small" color="danger" fill="outline" disabled={busy} onClick={() => void remove()}>
            删除路由
          </Button>
        </div>
      )}

      <div className="pt-1">
        <p className="mb-1 text-[11px] font-medium text-slate-300">通知渠道（只读 + 测试）</p>
        {channels.length === 0 ? (
          <p className="px-1 text-[10px] text-slate-600">无渠道——在桌面端设置中创建（密钥管理归桌面）。</p>
        ) : (
          <ChannelTestList />
        )}
      </div>
    </div>
  )
}

/** 渠道只读清单 + 每渠道发送测试（ok=false 如实展示失败文案） */
function ChannelTestList() {
  const channelsQuery = useQuery({
    queryKey: ['notify', 'channels'],
    queryFn: notifyApi.channels,
    staleTime: 60_000,
  })
  const [testingId, setTestingId] = useState<number | null>(null)
  const [results, setResults] = useState<Record<number, string>>({})

  const test = async (id: number) => {
    setTestingId(id)
    try {
      const res = await notifyApi.testChannel(id)
      setResults(prev => ({
        ...prev,
        [id]: res.ok ? '测试消息已投递' : `投递失败：${res.message ?? '未知原因'}`,
      }))
    } catch (e) {
      setResults(prev => ({
        ...prev,
        [id]: e instanceof ApiError || e instanceof Error ? e.message : '测试失败',
      }))
    } finally {
      setTestingId(null)
    }
  }

  return (
    <List className="rounded-xl border border-slate-800 bg-slate-900/60">
      {(channelsQuery.data ?? []).map(c => (
        <List.Item
          key={c.id}
          extra={
            <Button
              size="mini"
              fill="outline"
              loading={testingId === c.id}
              onClick={() => void test(c.id)}
            >
              测试
            </Button>
          }
          description={`${c.channel_type}${c.has_secret ? ' · 含密钥' : ''}${
            results[c.id] ? ` · ${results[c.id]}` : ''
          }`}
        >
          <span className="text-slate-200">{c.name}</span>
        </List.Item>
      ))}
    </List>
  )
}

export default function SettingsPage() {
  const queryClient = useQueryClient()
  const [subscribing, setSubscribing] = useState(false)
  const [testing, setTesting] = useState(false)

  const vapidQuery = useQuery({ queryKey: ['push', 'vapid'], queryFn: pushApi.vapidPublic })
  const devicesQuery = useQuery({ queryKey: ['push', 'devices'], queryFn: pushApi.list })
  const vapid = vapidQuery.data ?? ''
  const vapidState = pushVapidState(vapidQuery)
  const devicesState = pushDevicesState(devicesQuery)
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
          告警触达（监控外推）
        </h2>
        <MonitorRouteCard />
      </section>
      <section>
        <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
          通知推送（Web Push）
        </h2>
        {vapidState === 'loading' ? (
          <div className="flex items-center gap-2 px-1 py-3 text-sm text-slate-400">
            <SpinLoading style={{ '--size': '18px' }} /> 加载中…
          </div>
        ) : vapidState === 'error' ? (
          <div role="alert" className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-4 text-sm text-rose-300">
            推送配置加载失败：{vapidQuery.error instanceof Error ? vapidQuery.error.message : '未知错误'}
            <Button size="mini" fill="outline" onClick={() => void vapidQuery.refetch()}>重试</Button>
          </div>
        ) : vapidState === 'unconfigured' ? (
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
            {devicesState === 'loading' ? (
              <div className="flex items-center gap-2 px-1 py-2 text-sm text-slate-400">
                <SpinLoading style={{ '--size': '18px' }} /> 加载中…
              </div>
            ) : devicesState === 'error' ? (
              <div role="alert" className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-300">
                设备清单加载失败：{devicesQuery.error instanceof Error ? devicesQuery.error.message : '未知错误'}{' '}
                <Button size="mini" fill="outline" onClick={() => void devicesQuery.refetch()}>重试</Button>
              </div>
            ) : devicesState === 'empty' ? (
              <p className="px-1 text-xs text-slate-500">
                尚无已订阅设备——点击上方按钮，允许通知后本机将出现在清单中。
              </p>
            ) : (
              <List className="rounded-xl border border-slate-800 bg-slate-900/60">
                {devices.map((d) => (
                  <List.Item
                    key={d.id}
                    description={`订阅于 ${
                      // M110：契约键是 created_at；缺失/非法日期如实显示「—」而不是 Invalid Date
                      d.created_at ? new Date(d.created_at).toLocaleString('zh-CN') : '—'
                    }`}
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
