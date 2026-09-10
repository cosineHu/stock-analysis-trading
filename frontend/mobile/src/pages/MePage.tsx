import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useNavigate } from 'react-router-dom'
import { Button, List, SpinLoading, Tag, Toast } from 'antd-mobile'
import { authApi } from '../api/auth'
import type { DataTableStatus, DataStatus } from '../api/data'
import { dataApi } from '../api/data'
import { ApiError } from '../api/client'

// 设置页（票 01，/m/me tab 内）：GET /api/auth/me 用户名/角色 + GET /api/data/status
// 数据源状态只读 + 退出（POST /api/auth/logout → 跳 /m/login）。
// 可编辑配置（/api/settings/*）在 /m/settings，由后续票填实。

const ROLE_LABEL: Record<string, string> = {
  ADMIN: '管理员',
  USER: '用户',
}

function DataTableRows({ status }: { status: DataStatus }) {
  // 有数据的表（M2 起仅 enriched 真实，其余表位 null 不渲染）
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
  const meQuery = useQuery({ queryKey: ['auth', 'me'], queryFn: authApi.me })
  const statusQuery = useQuery({ queryKey: ['data', 'status'], queryFn: dataApi.status })

  const onLogout = async () => {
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
            {meQuery.error instanceof ApiError ? meQuery.error.message : '加载失败'}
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
          数据源状态（只读）
        </h2>
        {statusQuery.isPending ? (
          <div className="flex items-center gap-2 px-1 py-3 text-sm text-slate-400">
            <SpinLoading style={{ '--size': '18px' }} /> 加载中…
          </div>
        ) : statusQuery.isError ? (
          <p className="px-1 py-3 text-sm text-red-400">
            {statusQuery.error instanceof ApiError ? statusQuery.error.message : '加载失败'}
          </p>
        ) : (
          <List className="rounded-xl border border-slate-800 bg-slate-900/60">
            <DataTableRows status={statusQuery.data} />
          </List>
        )}
      </section>

      <Button block color="danger" fill="outline" size="large" onClick={() => void onLogout()}>
        退出登录
      </Button>
    </div>
  )
}
