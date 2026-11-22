// K 线温度带 / 量能分位（M69）——投资科学「K线+温度带」与汪汪队
//「成交额分位 · 明显异动」形态的纯函数层（无 DOM 依赖，node:test 直测）。
// 温度带：环境历史（regime history，全市场口径）按日期 join 到 K 线轴，
// 缺日不造柱；量能分位：今日成交量在近 N 日窗口的分位（wangwang 口径
// 分位 + 明显异动标签）。
import { scoreTone } from './marketRadar.ts'

// ── 温度带 ────────────────────────────────────────────────────────────

export interface TempBandPoint {
  time: string
  /** 环境综合分 0-100 */
  value: number
  /** scoreTone 五档色（红强绿弱） */
  color: string
}

/**
 * regime 历史按日期 join K 线日期轴 → 柱数据（按 klineDates 顺序）。
 * 无历史/当日缺环境分 → 无柱（不补零不造数）；score 非有限数跳过。
 */
export function buildTempBands(
  regimeRows: readonly { date: string; score: number }[],
  klineDates: readonly string[],
): TempBandPoint[] {
  const byDate = new Map<string, number>()
  for (const r of regimeRows) {
    if (r?.date && Number.isFinite(r.score)) byDate.set(r.date, r.score)
  }
  const out: TempBandPoint[] = []
  for (const date of klineDates) {
    const score = byDate.get(date)
    if (score == null) continue
    out.push({ time: date, value: score, color: scoreTone(score) })
  }
  return out
}

// ── 量能分位 ──────────────────────────────────────────────────────────

export interface VolumePctile {
  /** 今日成交量在窗口内的分位（0-100 整数，舍入） */
  pctile: number
  /** wangwang 标签口径：≥80 明显放量 / ≤20 明显缩量 / 其余普通 */
  label: '明显放量' | '明显缩量' | '普通'
  /** 实际参与统计的窗口样本数（如实回显） */
  window: number
}

/**
 * 今日成交量分位。volumes 按时间升序（末位=今日），窗口=今日之前的最近
 * windowSize 个有效样本；有效样本 < minSamples（20）→ null（样本不足不造）。
 * 今日量缺失 → null。
 */
export function volumePercentile(
  volumes: readonly (number | null | undefined)[],
  windowSize = 60,
  minSamples = 20,
): VolumePctile | null {
  const today = volumes.length > 0 ? volumes[volumes.length - 1] : null
  if (today == null || !Number.isFinite(today)) return null
  const history: number[] = []
  for (let i = volumes.length - 2; i >= 0 && history.length < windowSize; i--) {
    const v = volumes[i]
    if (v != null && Number.isFinite(v)) history.push(v)
  }
  if (history.length < minSamples) return null
  const below = history.filter(v => v <= (today as number)).length
  const pctile = Math.round((below / history.length) * 100)
  return {
    pctile,
    label: pctile >= 80 ? '明显放量' : pctile <= 20 ? '明显缩量' : '普通',
    window: history.length,
  }
}
