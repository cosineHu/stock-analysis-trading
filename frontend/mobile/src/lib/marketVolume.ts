// 市场量能卡纯逻辑（M134）——看盘页「量能 · 量比与放量」卡的数据整形层
// （无 DOM 依赖，node:test 直测）。
//
// 数据面：/api/overview/market 的 activity 族。M129 起这四个键是真值：
//   vol_ratio       = 全市场非空 vol_ratio_5d（今日量 ÷ 前 5 日均量）的算术均值
//   high_vol_ratio  = vol_ratio_5d ≥ 1.5 的家数占 breadth.total 的**百分比**
//   avg_turnover    = 换手率均值（**本部署 turnover_rate 列全空 → 恒 0**）
//   high_turnover   = 换手率 ≥ 5% 的家数（同上，恒 0）
//
// 两个易错点，都在这里收口：
// ① `high_vol_ratio` 是**百分比**不是家数——桌面 vendor 的 KpiCell 直接当
//    「放量占比 14.8%」用，若按家数渲染会显示成 14.8 家（少两个数量级）。
// ② `avg_turnover`/`high_turnover` 在本部署是**真无数据**（不是 0% 换手），
//    必须能区分「有值且为 0」与「无该列」——否则用户会把「换手率全 0%」
//    当成极端缩量的市场信号。判定依据：两者同时为 0 且 total > 0 时视为缺列。

/** 量能卡的一格。 */
export interface VolumeCell {
  label: string
  /** 展示文本；`—` = 该格无数据（不补零） */
  value: string
  /** 一句话解释（悬停/副标题用） */
  hint: string
  /** 语义色（tailwind class）；null = 中性 */
  tone: string | null
}

/** activity 族原始形状（与 api/market.ts 的 MarketOverview.activity 对齐）。 */
export interface ActivityInput {
  avg_turnover?: number | null
  high_turnover?: number | null
  high_vol_ratio?: number | null
  vol_ratio?: number | null
}

const finite = (v: unknown): number | null =>
  typeof v === 'number' && Number.isFinite(v) ? v : null

/**
 * 换手率族是否在本部署有数据。
 *
 * <p>判定：`avg_turnover` 与 `high_turnover` 同时为 0（或 null）且市场非空 →
 * 视为**缺列**。理由：全市场 5000+ 标的换手率均值恰好 0.000 且无一只 ≥5%，
 * 在真实市场不可能（除非全部停牌，而停牌已被装配期过滤）。
 *
 * @param activity 数据面
 * @param total    当日活跃标的数（breadth.total）
 */
export function turnoverAvailable(
  activity: ActivityInput | null | undefined,
  total: number | null | undefined,
): boolean {
  const a = activity ?? {}
  const avg = finite(a.avg_turnover)
  const high = finite(a.high_turnover)
  if (avg == null && high == null) return false
  const t = finite(total) ?? 0
  if (t <= 0) return false
  return !((avg ?? 0) === 0 && (high ?? 0) === 0)
}

/**
 * 量比强度分档（0-100 视觉宽度 + 语义色）。
 *
 * <p>口径对齐上游 emotion_score 的 money 维子项区间：`avg_vol_ratio` 归一化域
 * `[0.6, 1.8]`。这里只做**展示分档**，不参与评分（评分在后端）。
 */
export function volRatioTone(volRatio: number | null): string | null {
  if (volRatio == null) return null
  if (volRatio >= 1.5) return 'text-red-400' // 显著放量（A 股红强）
  if (volRatio >= 1.1) return 'text-amber-400' // 温和放量
  if (volRatio >= 0.9) return 'text-slate-300' // 平量
  return 'text-emerald-400' // 缩量
}

/**
 * 量能卡四格。
 *
 * @param activity activity 族
 * @param total    breadth.total（换手率缺列判定用）
 */
export function volumeCells(
  activity: ActivityInput | null | undefined,
  total: number | null | undefined,
): VolumeCell[] {
  const a = activity ?? {}
  const volRatio = finite(a.vol_ratio)
  const highPct = finite(a.high_vol_ratio)
  const turnoverOk = turnoverAvailable(a, total)
  const avgTurnover = turnoverOk ? finite(a.avg_turnover) : null
  const highTurnover = turnoverOk ? finite(a.high_turnover) : null

  return [
    {
      label: '平均量比',
      value: volRatio == null ? '—' : volRatio.toFixed(2),
      hint: '今日成交量 ÷ 前 5 日均量，全市场算术均值',
      tone: volRatioTone(volRatio),
    },
    {
      label: '放量占比',
      // high_vol_ratio 是百分比，不是家数（见文件头 ①）
      value: highPct == null ? '—' : `${highPct.toFixed(1)}%`,
      hint: '量比 ≥ 1.5 的标的占全市场比例',
      tone: highPct == null ? null : highPct >= 12 ? 'text-red-400' : 'text-slate-300',
    },
    {
      label: '平均换手',
      // 本部署无该列 → —（不是 0.0%）；见文件头 ②
      value: avgTurnover == null ? '—' : `${avgTurnover.toFixed(2)}%`,
      hint: turnoverOk ? '全市场换手率算术均值' : '本部署 turnover_rate 列无数据',
      tone: null,
    },
    {
      label: '高换手家数',
      value: highTurnover == null ? '—' : String(Math.round(highTurnover)),
      hint: turnoverOk ? '换手率 ≥ 5% 的标的数' : '本部署 turnover_rate 列无数据',
      tone: null,
    },
  ]
}
