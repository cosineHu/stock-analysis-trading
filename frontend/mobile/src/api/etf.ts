// ETF 看板 API（mobile-etf 票）：EtfBoardController GET /api/etf/board 只读
// 镜像（桌面 custom/etf 看板页同构）。纯本地数据面投影（零外呼）：
// instruments_etf 目录 × kline_etf_enriched 最新分区——看板是已同步数据的
// 真实视图；目录有而行情缺 → 行情列 null（不补零，ADR-0003）。
// 口径注意：change_pct 是**百分数**（0.97 = +0.97%，与股票 detail 面一致），
// 不同于 abnormal/rps 的比例口径——UI 原样展示不做 ×100。
import { apiGet } from './client'

export interface EtfBoardRow {
  symbol: string
  name: string
  close: number | null
  /** 当日涨跌幅（**百分数**，0.97 = +0.97%）；行情缺为 null */
  change_pct: number | null
  volume: number | null
  amount: number | null
}

export interface EtfBoard {
  as_of: string | null
  total: number
  rows: EtfBoardRow[]
}

export const etfApi = {
  board: () => apiGet<EtfBoard>('/etf/board'),
}
