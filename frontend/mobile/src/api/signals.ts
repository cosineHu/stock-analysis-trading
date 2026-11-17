// 信号库 API（mobile-signals 票）：CustomSignalTspController 7 端点协议镜像
// （桌面 custom/signals 同构）。移动面取舍：**只做查看 + 归档/恢复 + 删除**
// ——多条件表达式构建器是重表单（字段/操作符/前后天数），移动低频且易错，
// 新建/编辑仍归桌面（同「分组重命名归桌面」惯例）。归档为可逆标记位，
// 不影响已引用的策略/监控编译注入，只影响信号库可见性（后端语义）。
import { apiDelete, apiGet, apiPost } from './client'

export interface SignalCondition {
  left: string
  /** > >= < <= == != cross_up cross_down */
  op: string
  /** 数字常量，或 "field:xxx" 引用另一字段 */
  right: string | number
  leftDays?: number
  rightDays?: number
}

export interface CustomSignal {
  id: string
  name: string
  kind: 'entry' | 'exit' | 'both'
  conditions: SignalCondition[]
  enabled: boolean
  timeframe?: 'daily' | 'intraday'
  min_bars?: number
  column?: string
  /** 可逆归档位（隐藏于信号库/选择器，不影响编译注入） */
  archived?: boolean
  archived_at?: string | null
  created_at?: string | null
}

export interface SignalOptions {
  fields: { key: string; label: string }[]
  operators: string[]
  kinds: { key: string; label: string }[]
  maxDays: number
}

export const signalApi = {
  /** GET /api/custom-signals → { signals }（created_at 倒序，服务端已排序） */
  list: () => apiGet<{ signals: CustomSignal[] }>('/custom-signals'),
  /** GET /options：字段/操作符/触发种类枚举（详情弹窗展示用） */
  options: () => apiGet<SignalOptions>('/custom-signals/options'),
  /** POST /{id}/archive：可逆归档 */
  archive: (id: string) => apiPost<{ ok: boolean }>(`/custom-signals/${encodeURIComponent(id)}/archive`),
  /** POST /{id}/unarchive：恢复 */
  unarchive: (id: string) => apiPost<{ ok: boolean }>(`/custom-signals/${encodeURIComponent(id)}/unarchive`),
  /** DELETE /{id} */
  remove: (id: string) => apiDelete<{ ok: boolean }>(`/custom-signals/${encodeURIComponent(id)}`),
}
