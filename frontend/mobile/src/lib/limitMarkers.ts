// 日 K 涨跌停标注（板/炸/跌/翘）——M55 移动端呈现面。
//
// 数据面 = M53 后端 `/api/kline/daily` 行上的四信号 + 连板数 + 判定价列；
// 口径镜像桌面 vendor `external/tick-stock-panel/frontend/src/components/
// StockDailyKChart.tsx` 的 `buildLimitMarkers` / `isRecoveredLimitDown`
//（同一优先级、同一判定价几何、同一配色），保证双端同图同义。
//
// 优先级（一行至多一条，与 vendor 逐字一致）：跌 > 炸 > 板 > 翘。
// 「翘板」用判定价几何（raw_low 触到跌停判定价且 raw_close 回到其上）——
// 旧信号列 `signal_limit_down_recovery` 只涵盖收阳，引擎判定价能识别两种阴阳；
// 判定价缺列（键缺/非有限）时才回退旧信号列。缺列即不标注，不臆造。
//
// 本文件是纯函数（无 DOM/图表依赖），故可在 node:test 里直测；
// `date` 字段而非 lightweight-charts 的 `time` —— 面板层负责 time 映射。

/** 标注事件来源（与 vendor ChartMarker.event 同枚举）。 */
export type LimitMarkerEvent = 'limit_up' | 'broken_limit_up' | 'limit_down' | 'limit_down_recovery'

/** 标注所在侧（lightweight-charts SeriesMarkerPosition 的子集）。 */
export type LimitMarkerPosition = 'aboveBar' | 'belowBar'

/** 一行日 K 中标注所需的最小投影（结构类型——调用方传完整 KlineDailyRow 亦可）。 */
export interface LimitMarkerRow {
  date?: string | null
  signal_limit_up?: boolean | null
  signal_limit_down?: boolean | null
  signal_broken_limit_up?: boolean | null
  signal_limit_down_recovery?: boolean | null
  consecutive_limit_ups?: number | null
  raw_low?: number | null
  raw_close?: number | null
  limit_down_price?: number | null
}

/** 一条标注（date/text/position/color 直接喂 lightweight-charts；event 供测试与图例）。 */
export interface LimitMarker {
  date: string
  text: string
  position: LimitMarkerPosition
  color: string
  event: LimitMarkerEvent
}

/** 配色（vendor 同值）：板黄 / 炸紫 / 跌青 / 翘蓝。 */
const COLOR_LIMIT_UP = '#FACC15'
const COLOR_BROKEN = '#8B5CF6'
const COLOR_LIMIT_DOWN = '#22D3EE'
const COLOR_RECOVERY = '#60A5FA'

function finitePositive(v: number | null | undefined): v is number {
  return typeof v === 'number' && Number.isFinite(v) && v > 0
}

/**
 * 翘板判定（vendor 同义）：判定价列存在时用几何（raw_low ≤ 判定价 且
 * raw_close > 判定价）；三值任一非有限/非正 → 不判翘；判定价键缺 → 回退旧信号列。
 */
export function isRecoveredLimitDown(row: LimitMarkerRow): boolean {
  if (row.limit_down_price === undefined || row.limit_down_price === null) {
    return row.signal_limit_down_recovery === true
  }
  const { raw_low: low, raw_close: close, limit_down_price: limit } = row
  if (!finitePositive(low) || !finitePositive(close) || !finitePositive(limit)) return false
  return low <= limit && close > limit
}

/**
 * 逐行构建标注。date 缺失/空串的行跳过（不造坐标）；信号 null/undefined 视为
 * 未命中（后端键缺不补 false）；连板数缺列或为 0 时按单板「板」兜底。
 */
export function buildLimitMarkers(rows: readonly LimitMarkerRow[]): LimitMarker[] {
  const out: LimitMarker[] = []
  for (const row of rows) {
    const date = typeof row.date === 'string' ? row.date.slice(0, 10) : ''
    if (!date) continue
    if (row.signal_limit_down === true) {
      out.push({
        date,
        text: '跌',
        position: 'belowBar',
        color: COLOR_LIMIT_DOWN,
        event: 'limit_down',
      })
    } else if (row.signal_broken_limit_up === true) {
      out.push({
        date,
        text: '炸',
        position: 'aboveBar',
        color: COLOR_BROKEN,
        event: 'broken_limit_up',
      })
    } else if (row.signal_limit_up === true) {
      const boards = row.consecutive_limit_ups ?? 1
      out.push({
        date,
        text: boards <= 1 ? '板' : String(boards),
        position: 'aboveBar',
        color: COLOR_LIMIT_UP,
        event: 'limit_up',
      })
    } else if (isRecoveredLimitDown(row)) {
      out.push({
        date,
        text: '翘',
        position: 'belowBar',
        color: COLOR_RECOVERY,
        event: 'limit_down_recovery',
      })
    }
  }
  return out
}

/** 图例（移动端一行小字 + 圆点；顺序与优先级一致，避免用户误读）。 */
export const LIMIT_MARKER_LEGEND: readonly { label: string; color: string; hint: string }[] = [
  { label: '板', color: COLOR_LIMIT_UP, hint: '涨停（数字=连板数）' },
  { label: '炸', color: COLOR_BROKEN, hint: '涨停炸板' },
  { label: '跌', color: COLOR_LIMIT_DOWN, hint: '跌停' },
  { label: '翘', color: COLOR_RECOVERY, hint: '跌停翘板' },
]