// 关键价位 API（mobile-levels 票）：StockLevelsTspController
// GET /api/stock-analysis/levels 只读镜像（桌面 custom/stock-analysis「个股分析」
// 页同构）。纯本地计算（零外呼）：kline 日线 250 日 → 11 组关键价位 + 摘要。
// 裸投影（无 COLA success 信封，client 层自适应直返）。
// 口径（对齐桌面 AnalysisKChart LEVEL_GROUPS / 排序语义）：
//  - side：resistance=当前价上方压力 / support=下方支撑 / neutral=枢轴 P；
//  - rank 仅 pivot 有（0=P、1=R1/S1、2=R2/S2、3=R3/S3）；strength 仅提示不参与排序；
//  - dates/series 是带状通道（布林/Keltner/ATR）日序列，与 dates 对齐、预热段
//    null（零编造如实）——移动卡不画曲线，通道最新值已在 levels 行内，曲线留桌面；
//  - 该标的无日 K（ETF 未同步/代码不存在）→ close null + summary「无数据」+ 全组空。
import { apiGet } from './client'

export type LevelSide = 'resistance' | 'support' | 'neutral'

export interface PriceLevel {
  value: number
  label: string
  type: string
  side: LevelSide
  strength?: 'strong' | 'medium' | 'weak'
  /** 档位（仅 pivot）：0=P、1=R1/S1、2=R2/S2、3=R3/S3 */
  rank?: number
}

export interface LevelSeries {
  upper?: (number | null)[]
  lower?: (number | null)[]
  mid?: (number | null)[]
}

export interface StockLevels {
  levels: Record<string, PriceLevel[]>
  close: number | null
  summary: string
  symbol: string
  /** 与 series 对齐的交易日序列（供图表；移动卡不用） */
  dates?: string[]
  series?: Record<string, LevelSeries>
}

export const levelsApi = {
  get: (symbol: string, days = 250) =>
    apiGet<StockLevels>(`/stock-analysis/levels?symbol=${encodeURIComponent(symbol)}&days=${days}`),
}
