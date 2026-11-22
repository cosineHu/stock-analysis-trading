// K 线副图数据构建（M70）——投资科学多副图形态（量/MACD/KDJ）的纯函数层
// （无 DOM 依赖，node:test 直测）。数据面 = /api/kline/daily 行内已有列
//（volume/macd_dif/macd_dea/macd_hist/kdj_k/kdj_k/kdj_j），此前移动端零消费。
// 缺列/缺行如实跳点（不造 0）。A 股语义：涨=红 跌=绿。

export interface PaneBar {
  time: string
  value: number
  color: string
}

export interface PanePoint {
  time: string
  value: number
}

export interface PaneRowInput {
  date: string
  open: number
  close: number
  volume?: number | null
  macd_dif?: number | null
  macd_dea?: number | null
  macd_hist?: number | null
  kdj_k?: number | null
  kdj_d?: number | null
  kdj_j?: number | null
}

const RED = '#ef4444'
const GREEN = '#22c55e'

/** 量：按当日涨跌着色（收 ≥ 开 红 / 否则绿）；volume 缺失跳柱。 */
export function buildVolumeBars(rows: readonly PaneRowInput[]): PaneBar[] {
  const out: PaneBar[] = []
  for (const r of rows) {
    if (r.volume == null || !Number.isFinite(r.volume)) continue
    out.push({
      time: r.date,
      value: r.volume,
      color: r.close >= r.open ? RED : GREEN,
    })
  }
  return out
}

/** MACD 柱：hist ≥ 0 红 / 负 绿；hist 缺失跳柱（dif/dea 由线构建器单独处理）。 */
export function buildMacdHist(rows: readonly PaneRowInput[]): PaneBar[] {
  const out: PaneBar[] = []
  for (const r of rows) {
    if (r.macd_hist == null || !Number.isFinite(r.macd_hist)) continue
    out.push({ time: r.date, value: r.macd_hist, color: r.macd_hist >= 0 ? RED : GREEN })
  }
  return out
}

/** 单指标线（MACD dif/dea）：缺失跳点。 */
export function buildIndicatorLine(
  rows: readonly PaneRowInput[],
  pick: (r: PaneRowInput) => number | null | undefined,
): PanePoint[] {
  const out: PanePoint[] = []
  for (const r of rows) {
    const v = pick(r)
    if (v == null || !Number.isFinite(v)) continue
    out.push({ time: r.date, value: v })
  }
  return out
}

/** KDJ 三线（K/D/J 各自独立跳点，互不拖累）。 */
export function buildKdjLines(rows: readonly PaneRowInput[]): {
  k: PanePoint[]
  d: PanePoint[]
  j: PanePoint[]
} {
  return {
    k: buildIndicatorLine(rows, r => r.kdj_k),
    d: buildIndicatorLine(rows, r => r.kdj_d),
    j: buildIndicatorLine(rows, r => r.kdj_j),
  }
}
