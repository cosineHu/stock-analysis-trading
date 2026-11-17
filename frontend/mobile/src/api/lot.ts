// 持仓台账 API（mobile-lots 票）：LotTspController 3 端点协议镜像（桌面
// custom/lots 同构——移动为独立代码库不跨库引用，契约为准）。后端
// normalize→validate fail-closed（qty/cost 必须正数，target/stop ≥0 可 0=
// 不设）+ upsert（带 id 更新/无 id 新建）+ per-user 50 上限；引擎每轮从
// lots 表现读派生虚拟规则（target/stop 价格规则 + remind/lead 日期规则），
// 增删改下一轮即生效，无需另行同步监控规则。
import { apiDelete, apiGet, apiPost } from './client'

export interface Lot {
  id: string
  symbol: string
  qty: number
  cost_price: number
  buy_date?: string | null
  /** 止盈%（≥0；0 = 不设） */
  target_pct: number
  /** 止损%（≥0；0 = 不设） */
  stop_pct: number
  /** 提醒日（YYYY-MM-DD，可空） */
  remind_date?: string | null
  /** 提醒日提前天数（日期规则触发提前量） */
  lead_days: number
  created_at?: string
}

export const lotApi = {
  /** GET /api/lots：本人批次集（id 升序） */
  list: () => apiGet<{ lots: Lot[] }>('/lots'),
  /** POST /api/lots：建/改（upsert），返回规范化后契约形状 */
  save: (lot: Partial<Lot>) => apiPost<{ ok: boolean; lot: Lot }>('/lots', lot),
  /** DELETE /api/lots/{id}：未知/他人 id 一律 400 LOT-001 */
  remove: (id: string) => apiDelete<{ ok: boolean }>(`/lots/${encodeURIComponent(id)}`),
}
