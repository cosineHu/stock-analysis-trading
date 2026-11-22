// 筹码分布（M70）——投资科学/同花顺「筹码图」形态的纯函数层（node:test 直测）。
// 算法：逐日把成交量三角分布铺在 [low, high] 价格区间（峰值在均价），历史筹码
// 按固定日衰减近似老化；本部署日线行无 turnover_rate 列 → 用固定衰减系数
// 近似并在 UI 明示口径（近似值，各软件口径不一）。输出价格分箱 + 获利比例
//（成本低于现价的筹码占比）。

export interface ChipBin {
  /** 分箱中位价 */
  price: number
  /** 分箱筹码量（归一前相对量） */
  chips: number
}

export interface ChipProfile {
  bins: ChipBin[]
  /** 获利比例 0-100（成本 < 现价的筹码占比，四舍五入整数） */
  profitPct: number
  /** 现价（取 K 线最后一行 close） */
  currentPrice: number
  /** 实际参与计算的交易日数 */
  days: number
  /** 衰减系数（口径回显） */
  decay: number
}

interface ChipRowInput {
  date: string
  low: number
  high: number
  close: number
  volume?: number | null
}

/**
 * 筹码分布近似计算。rows 按时间升序（末行=最新）。
 * - bins：min(low)..max(high) 均分 binsCount 档（默认 60）
 * - 每日：该日 volume 三角分布（峰在 (low+high+2×close)/4 均价）铺进区间内分箱；
 *   先对全箱衰减 decay 再加新量（老筹码老化）
 * - volume 缺失/非正、low>high 的行跳过（不造）
 * - 有效交易日 < minDays（默认 10）→ null（样本不足不造）
 */
export function buildChipProfile(
  rows: readonly ChipRowInput[],
  opts: { binsCount?: number; decay?: number; minDays?: number } = {},
): ChipProfile | null {
  const binsCount = opts.binsCount ?? 60
  const decay = opts.decay ?? 0.98
  const minDays = opts.minDays ?? 10
  if (rows.length === 0) return null

  const lows = rows.map(r => r.low)
  const highs = rows.map(r => r.high)
  const lo = Math.min(...lows)
  const hi = Math.max(...highs)
  if (!(hi > lo)) return null
  const step = (hi - lo) / binsCount

  const acc = new Float64Array(binsCount)
  let days = 0
  for (const r of rows) {
    if (r.volume == null || !Number.isFinite(r.volume) || r.volume <= 0) continue
    if (!(r.low <= r.high) || !Number.isFinite(r.low) || !Number.isFinite(r.high)) continue
    days++
    // 老筹码衰减（近似换手老化）
    for (let i = 0; i < binsCount; i++) acc[i] *= decay
    // 三角分布：峰位 = 当日均价（low/high 各 1 权 + close 2 权），夹回 [low, high]
    const peak = Math.min(r.high, Math.max(r.low, (r.low + r.high + 2 * r.close) / 4))
    const v = r.volume
    for (let i = 0; i < binsCount; i++) {
      const binLow = lo + i * step
      const binHigh = binLow + step
      const mid = binLow + step / 2
      if (binHigh < r.low || binLow > r.high) continue
      // 三角权重：距峰越近权重越高（峰=1，边界=0），截断区间取中点值
      const w = mid <= peak
        ? Math.max(0, (mid - r.low) / Math.max(1e-12, peak - r.low))
        : Math.max(0, (r.high - mid) / Math.max(1e-12, r.high - peak))
      acc[i] += v * w * step
    }
  }
  if (days < minDays) return null

  const current = rows[rows.length - 1].close
  const total = acc.reduce((s, x) => s + x, 0)
  if (!(total > 0)) return null
  const bins: ChipBin[] = []
  let below = 0
  for (let i = 0; i < binsCount; i++) {
    if (acc[i] <= 0) continue
    const price = lo + (i + 0.5) * step
    bins.push({ price, chips: acc[i] })
    if (price < current) below += acc[i]
  }
  return {
    bins,
    profitPct: Math.round((below / total) * 100),
    currentPrice: current,
    days,
    decay,
  }
}
