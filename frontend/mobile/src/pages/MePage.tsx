import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useNavigate } from 'react-router-dom'
import { Button, Dialog, Input, List, SpinLoading, Tag, Toast } from 'antd-mobile'
import { useState } from 'react'
import { authApi } from '../api/auth'
import type { AuthDevice } from '../api/auth'
import type { DataTableStatus, DataStatus } from '../api/data'
import { dataApi } from '../api/data'
import { clearTokens, getApiBase, getOrCreateDeviceId, isNative, isValidApiBase, setApiBase } from '../api/native'

// 设置页（票 01，/m/me tab 内）：GET /api/auth/me 用户名/角色 + GET /api/data/status
// 数据源状态只读 + 退出（POST /api/auth/logout → 跳 /m/login）。
// 原生壳（M10a 票03）：额外显示「后端 API 地址」设置项（localStorage 持久化，保存即
// 生效并重拉全部查询）；退出改为清本地 token（后端吊销端点 M10b 再接）。
// 可编辑配置（/api/settings/*）在 /m/settings，由后续票填实。

const ROLE_LABEL: Record<string, string> = {
  ADMIN: '管理员',
  USER: '用户',
}

/** 更多功能入口：非 tab 有壳页（含 tab 达不到的全部面） */
const MORE_PAGES: ReadonlyArray<{ path: string; title: string }> = [
  { path: '/assistant', title: 'AI 助手' },
  { path: '/lots', title: '持仓台账' },
  { path: '/abnormal', title: '异动雷达' },
  { path: '/recap', title: '复盘数据' },
  { path: '/signals', title: '信号库' },
  { path: '/factors', title: '因子库' },
  { path: '/rps', title: '板块轮动' },
  { path: '/screener', title: '智能选股' },
  { path: '/paper', title: '模拟盘' },
  { path: '/etf', title: 'ETF 看板' },
  { path: '/regime', title: '市场环境' },
  { path: '/sync', title: '数据同步' },
  { path: '/concept-analysis', title: '概念·行业' },
  { path: '/limit-ladder', title: '连板梯队' },
  { path: '/knowledge', title: '知识库' },
  { path: '/fund', title: '基金' },
  { path: '/heatmap', title: '热力图' },
  { path: '/events', title: '事件日历' },
  { path: '/research', title: 'Agent 对话' },
  { path: '/artifacts', title: '研究档案' },
  { path: '/lab', title: '实验室战报' },
  { path: '/backtest', title: '策略回测' },
  { path: '/track', title: '策略观察' },
  { path: '/settings', title: '设置' },
]

function DataTableRows({ status }: { status: DataStatus }) {  // 有数据的表（M2 起仅 enriched 真实，其余表位 null 不渲染）
  const tables: [string, DataTableStatus][] = []
  for (const [name, table] of Object.entries(status)) {
    if (name !== 'storage' && table !== null && 'latest_date' in table) {
      tables.push([name, table])
    }
  }
  return (
    <>
      {tables.map(([name, table]) => (
        <List.Item key={name} description={`最新数据 ${table.latest_date} · 覆盖 ${table.symbols_covered} 标的`}>
          <span className="text-slate-200">{name}</span>
          <span className="ml-2 text-xs text-slate-500">
            {table.rows.toLocaleString()} 行 / {table.trading_days} 交易日
          </span>
        </List.Item>
      ))}
      <List.Item description={`Parquet 文件 ${status.storage.enriched_files} 个`}>
        <span className="text-slate-200">存储</span>
        <span className="ml-2 text-xs text-slate-500">
          共 {status.storage.total_size_mb.toFixed(2)} MB
        </span>
      </List.Item>
    </>
  )
}

export default function MePage() {
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const native = isNative()
  const [apiBaseDraft, setApiBaseDraft] = useState(() => (native ? getApiBase() : ''))
  const meQuery = useQuery({ queryKey: ['auth', 'me'], queryFn: authApi.me })
  const statusQuery = useQuery({ queryKey: ['data', 'status'], queryFn: dataApi.status })

  const onSaveApiBase = () => {
    try {
      setApiBase(apiBaseDraft)
      Toast.show({ icon: 'success', content: '已保存，正在刷新数据' })
      // 换地址后全部查询失效，按新 base 重拉
      void queryClient.invalidateQueries()
    } catch {
      Toast.show({ content: 'API 地址须为 http(s):// 完整地址', position: 'top' })
    }
  }

  const onLogout = async () => {
    if (native) {
      clearTokens()
      queryClient.clear()
      Toast.clear()
      navigate('/login', { replace: true })
      return
    }
    try {
      await authApi.logout()
    } catch {
      /* 会话已失效也照常回登录页 */
    }
    queryClient.clear()
    Toast.clear()
    navigate('/login', { replace: true })
  }

  return (
    <div className="space-y-4">
      <section className="rounded-xl border border-slate-800 bg-slate-900/60 p-4">
        {meQuery.isPending ? (
          <div className="flex items-center gap-2 text-sm text-slate-400">
            <SpinLoading style={{ '--size': '18px' }} /> 加载中…
          </div>
        ) : meQuery.isError ? (
          <p className="text-sm text-red-400">
            {meQuery.error instanceof Error ? meQuery.error.message : '加载失败'}
          </p>
        ) : (
          <div className="flex items-center justify-between">
            <div>
              <p className="text-base font-medium text-slate-100">{meQuery.data.username}</p>
              <p className="mt-1 text-xs text-slate-500">
                {meQuery.data.nickname ?? '未设置昵称'}
              </p>
            </div>
            <Tag color="primary" fill="outline">
              {ROLE_LABEL[meQuery.data.role] ?? meQuery.data.role}
            </Tag>
          </div>
        )}
      </section>

      <section>
        <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
          更多功能
        </h2>
        <List className="rounded-xl border border-slate-800 bg-slate-900/60">
          {MORE_PAGES.map(p => (
            <List.Item
              key={p.path}
              onClick={() => navigate(p.path)}
              arrow
              className="text-sm text-slate-200"
            >
              {p.title}
            </List.Item>
          ))}
        </List>
      </section>

      {native && (
        <section>
          <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
            原生壳设置
          </h2>
          <List className="rounded-xl border border-slate-800 bg-slate-900/60">
            <List.Item title="后端 API 地址">
              <div className="flex w-full items-center gap-2">
                <Input
                  value={apiBaseDraft}
                  onChange={setApiBaseDraft}
                  placeholder="http://192.168.1.10:8080"
                  inputMode="url"
                  clearable
                />
                <Button
                  size="small"
                  color="primary"
                  disabled={!isValidApiBase(apiBaseDraft) || apiBaseDraft.trim() === ''}
                  onClick={onSaveApiBase}
                >
                  保存
                </Button>
              </div>
            </List.Item>
          </List>
          <p className="mt-1 px-1 text-xs text-slate-600">
            原生 App 直连后端的绝对地址，保存在本机；修改后立即生效
          </p>
        </section>
      )}

      <section>
        <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
          数据源状态（只读）
        </h2>
        {statusQuery.isPending ? (
          <div className="flex items-center gap-2 px-1 py-3 text-sm text-slate-400">
            <SpinLoading style={{ '--size': '18px' }} /> 加载中…
          </div>
        ) : statusQuery.isError ? (
          <p className="px-1 py-3 text-sm text-red-400">
            {statusQuery.error instanceof Error ? statusQuery.error.message : '加载失败'}
          </p>
        ) : (
          <List className="rounded-xl border border-slate-800 bg-slate-900/60">
            <DataTableRows status={statusQuery.data} />
          </List>
        )}
      </section>

      {/* M98 设备会话管理：原生壳（token 认证）才有意义——Web 端是单 session
          cookie，设备清单恒空。列出已登录设备 + 踢掉非本机设备。 */}
      {native && <DeviceSessions />}

      {/* M103 修改密码：后端与桌面端都有，移动端原本没有入口 */}
      <ChangePassword native={native} />

      <Button block color="danger" fill="outline" size="large" onClick={() => void onLogout()}>
        退出登录
      </Button>
    </div>
  )
}

/**
 * M103 修改密码（移动端原本无入口）。
 *
 * <p>后端 `POST /api/auth/change-password` 验旧密码后 BCrypt 换新，并顺带清
 * `failed_attempts` / `locked_until`（被锁的账号改密即解锁）。桌面端设置页有
 * 入口，移动端一直没有——手机丢失想改密码自救都做不到，只能去桌面端。
 *
 * <p>校验只做「非空 + 两次一致」：长度/复杂度策略在后端，前端重复实现会
 * 两边不一致（后端没拦的这里拦了，用户莫名其妙）。
 */
function ChangePassword({ native }: { native: boolean }) {
  const [open, setOpen] = useState(false)
  const [oldPwd, setOldPwd] = useState('')
  const [newPwd, setNewPwd] = useState('')
  const [confirmPwd, setConfirmPwd] = useState('')
  const [busy, setBusy] = useState(false)

  const reset = () => {
    setOldPwd('')
    setNewPwd('')
    setConfirmPwd('')
  }

  const submit = async () => {
    if (!oldPwd || !newPwd) {
      Toast.show({ content: '请填写原密码与新密码', position: 'top' })
      return
    }
    if (newPwd !== confirmPwd) {
      Toast.show({ content: '两次输入的新密码不一致', position: 'top' })
      return
    }
    setBusy(true)
    try {
      await authApi.changePassword(oldPwd, newPwd)
      Toast.show({ icon: 'success', content: '密码已更新' })
      setOpen(false)
      reset()
    } catch (e) {
      // 后端 AUTH-TSP-006「原密码不正确」等会走这里，原文透出即可
      Toast.show({ content: e instanceof Error ? e.message : '修改失败', position: 'top' })
    } finally {
      setBusy(false)
    }
  }

  return (
    <section>
      <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
        账号安全
      </h2>
      <List className="rounded-xl border border-slate-800 bg-slate-900/60">
        <List.Item
          onClick={() => { reset(); setOpen(true) }}
          arrow
          className="text-sm text-slate-200"
        >
          修改密码
        </List.Item>
      </List>
      <Dialog
        visible={open}
        title="修改密码"
        content={
          <div className="space-y-2">
            <Input
              type="password"
              placeholder="原密码"
              value={oldPwd}
              onChange={setOldPwd}
              clearable
            />
            <Input
              type="password"
              placeholder="新密码"
              value={newPwd}
              onChange={setNewPwd}
              clearable
            />
            <Input
              type="password"
              placeholder="再次输入新密码"
              value={confirmPwd}
              onChange={setConfirmPwd}
              clearable
            />
          </div>
        }
        closeOnAction
        actions={[
          { key: 'cancel', text: '取消' },
          {
            key: 'ok',
            text: '确认修改',
            bold: true,
            onClick: () => { void submit() },
          },
        ]}
        onClose={() => { if (!busy) setOpen(false) }}
      />
      <p className="mt-1 px-1 text-xs text-slate-600">
        修改后其他设备的登录状态不受影响。
        {/* M119：原文案无条件写「可在上方『登录设备』逐个踢下线」——但该区块
            仅原生壳渲染（Web 端是单 session cookie，设备清单恒空），浏览器里
            这句指向一个不存在的区块。按运行形态分别给准确说法。 */}
        {native
          ? '可在上方「登录设备」逐个踢下线。'
          : '本页为浏览器会话（无 App Token），不提供设备踢下线；原生 App 内可在「登录设备」处管理。'}
      </p>
    </section>
  )
}

/**
 * M98 设备会话管理（原生壳）：列出本账号已登录设备 + 踢掉非本机。
 *
 * <p>后端 `GET /api/auth/token/devices` + `POST /api/auth/token/revoke` 早已
 * 实现且 `AuthTokenFlowTest` 覆盖，但两端都无入口——用户看不到「我在哪些设备
 * 上登录着」，也踢不掉丢失的手机。这是原生壳的标配安全面。
 *
 * <p>本机判定：`getOrCreateDeviceId()` 是登录时上报的同一 device_id（M10a 票
 * 01 落 localStorage）。本机行不显示「退出」按钮——踢本机等于登出，走底部
 * 「退出登录」（那里还要清本地 token，语义不同）。
 */
function DeviceSessions() {
  const queryClient = useQueryClient()
  const devicesQ = useQuery({
    queryKey: ['auth', 'token-devices'],
    queryFn: authApi.devices,
    staleTime: 60_000,
  })
  const [busy, setBusy] = useState<string | null>(null)
  const myDeviceId = getOrCreateDeviceId()

  const revoke = async (d: AuthDevice) => {
    const ok = await Dialog.confirm({
      content: `退出设备「${d.device_name || d.device_id.slice(0, 8)}」？该设备需重新登录。`,
    })
    if (!ok) return
    setBusy(d.device_id)
    try {
      await authApi.revokeDevice(d.device_id)
      Toast.show({ content: '已退出该设备' })
      void queryClient.invalidateQueries({ queryKey: ['auth', 'token-devices'] })
    } catch (e) {
      Toast.show({ content: e instanceof Error ? e.message : '操作失败' })
    } finally {
      setBusy(null)
    }
  }

  const devices = devicesQ.data ?? []

  return (
    <section>
      <h2 className="mb-2 px-1 text-xs font-medium tracking-wider text-slate-500">
        登录设备
      </h2>
      {devicesQ.isPending ? (
        <div className="flex items-center gap-2 px-1 py-3 text-sm text-slate-400">
          <SpinLoading style={{ '--size': '18px' }} /> 加载中…
        </div>
      ) : devicesQ.isError ? (
        <p className="px-1 py-3 text-sm text-red-400">
          {devicesQ.error instanceof Error ? devicesQ.error.message : '加载失败'}
        </p>
      ) : devices.length === 0 ? (
        <p className="px-1 py-2 text-xs text-slate-500">
          暂无 token 登录的设备（Web 会话不计入此清单）
        </p>
      ) : (
        <List className="rounded-xl border border-slate-800 bg-slate-900/60">
          {devices.map(d => {
            const mine = d.device_id === myDeviceId
            return (
              <List.Item
                key={d.device_id}
                description={
                  <span className="text-[10px] text-slate-600">
                    {d.last_seen_at
                      ? `最近 ${new Date(d.last_seen_at).toLocaleString('zh-CN')}`
                      : '无活动记录'}
                    {d.status && d.status !== 'ACTIVE' ? ` · ${d.status}` : ''}
                  </span>
                }
                extra={
                  mine ? (
                    <Tag color="primary" fill="outline">
                      本机
                    </Tag>
                  ) : (
                    <Button
                      size="mini"
                      color="danger"
                      fill="outline"
                      loading={busy === d.device_id}
                      onClick={() => void revoke(d)}
                    >
                      退出
                    </Button>
                  )
                }
              >
                <span className="text-sm text-slate-200">
                  {d.device_name || d.device_id.slice(0, 12)}
                </span>
              </List.Item>
            )
          })}
        </List>
      )}
      <p className="mt-1 px-1 text-xs text-slate-600">
        踢掉丢失或不再使用的设备；被踢设备需重新登录
      </p>
    </section>
  )
}
