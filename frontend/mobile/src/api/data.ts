// GET /api/data/status（DataTspController，TSP 风格裸投影：直返 Map，无 COLA 信封）。
// 设置页只读展示（票 01）；M2 起仅 enriched 表真实，其余表位为预留 null 键。
import { apiGet } from './client'

export interface DataTableStatus {
  rows: number
  earliest_date: string
  latest_date: string
  symbols_covered: number
  trading_days: number
}

/** storage 块（DataStatusQryExe#storage，前端非可选键） */
export interface StorageStatus {
  daily_files: number
  daily_size_mb: number
  enriched_files: number
  enriched_size_mb: number
  minute_files: number
  minute_size_mb: number
  adj_factor_files: number
  adj_factor_size_mb: number
  instruments_files: number
  instruments_size_mb: number
  total_size_mb: number
}

export interface DataStatus {
  enriched: DataTableStatus | null
  storage: StorageStatus
  /** 其余表位（daily/index_daily/…）M2 恒 null，键位预留 */
  [table: string]: DataTableStatus | StorageStatus | null
}

export const dataApi = {
  status: () => apiGet<DataStatus>('/data/status'),
}
