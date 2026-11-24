// 概念涨停热度聚合（M17 题材热榜 + M21 题材库「涨停热度」段共用）：
// ext_gn_ths「所属概念」映射 × 当日涨停名单 → 概念涨停计数。
// 数据面：extdata rows（symbol+所属概念列投影）× limit-ladder tiers(status=limit_up)。
// 纯函数，无 IO——调用方负责拉数据。

/**
 * 属性标签排除名单：ext_gn_ths「所属概念」列混有非题材的属性/指数成分标签
 * （融资融券、沪深港通持股等）——成员基数大，涨停数天然高，混进热度榜会顶掉
 * 真题材（GUI 走查实证：热榜 Top3 曾被 融资融券/深股通 占据）。名单随数据面
 * 观察扩充。
 */
export const CONCEPT_EXCLUDE = new Set([
  '融资融券', '深股通', '沪股通', '转融券标的', '沪深300样本股', '上证50样本股',
  '上证180样本股', '中证500样本股', '中证800样本股', '中证1000样本股', 'MSCI中国',
  '富时罗素', '标普道琼斯', '创业板综', 'ST板块', '含可转债', '昨日涨停', '昨日连板',
  '昨日触板', '百元股', '低价股', '高送转', '预盈预增', '预亏预减', '机构重仓',
  '基金重仓', '社保重仓', 'QFII重仓', '券商重仓', '信托重仓', '保险重仓', '养老金持股',
])

/** 概念标签拆分：与 ConceptPage dimension-members 同一分隔符集合。 */
export function splitConceptLabels(raw: string | null | undefined): string[] {
  return raw ? raw.split(/[、，,；;|/\s-]+/).map(s => s.trim()).filter(Boolean) : []
}

export interface ConceptHeatRow {
  label: string
  /** 今日涨停数 */
  count: number
  /** 排名跃升（正=较昨日上升 N 位）；昨日面缺席/新上榜 → undefined（如实降级） */
  delta: number | undefined
}

/** symbol→涨停集合（tiers 中 status=limit_up 的行）。 */
export function limitUpSetOf(tiers: { boards: number; stocks: { symbol: string; status?: string | null }[] }[]): Map<string, number> {
  const out = new Map<string, number>()
  for (const t of tiers) {
    for (const s of t.stocks) {
      if (s.status === 'limit_up') out.set(s.symbol, t.boards)
    }
  }
  return out
}

/**
 * 昨日面日解析（M127）：只接受**严格早于** asOf 的 prevAsOf，否则 null。
 *
 * 为什么要这道钳：跃升 = 「昨日位次 − 今日位次」，两个面若方向反了（昨日晚于今日），
 * 差值符号与数值全无意义。此前调用方按设备时钟推昨日，实测给出的「昨日」
 * as_of=2026-11-23 竟比「今日」as_of=2026-11-20 晚三天——界面照常渲染一排箭头，
 * 数字全是编的（ADR-0003 反面）。把「不得倒序」写成纯函数并可单测，比在注释里
 * 提醒可靠。
 */
export function resolvePrevFace(asOf: string | null | undefined,
                                 prevAsOf: string | null | undefined): string | null {
  const a = String(asOf ?? '').trim()
  const p = String(prevAsOf ?? '').trim()
  if (!/^\d{4}-\d{2}-\d{2}$/.test(a) || !/^\d{4}-\d{2}-\d{2}$/.test(p)) return null
  return p < a ? p : null   // YYYY-MM-DD 字典序 == 时间序
}

/**
 * 聚合：概念涨停计数 +（昨日面在盘时）排名跃升。
 * rows = ext 表行（symbol 与概念字段两列投影）；labelOf = 概念字段取值函数。
 */
export function aggregateLimitHeat(
  rows: Record<string, string | null>[],
  labelOf: (row: Record<string, string | null>) => string | null,
  todaySet: Map<string, number>,
  prevSet: Map<string, number> | null,
): ConceptHeatRow[] {
  if (todaySet.size === 0) return []
  const countOf = (set: Map<string, number>): Map<string, number> => {
    const counts = new Map<string, number>()
    for (const row of rows) {
      const sym = row['symbol']
      if (sym == null || !set.has(sym)) continue
      for (const label of splitConceptLabels(labelOf(row))) {
        if (CONCEPT_EXCLUDE.has(label)) continue
        counts.set(label, (counts.get(label) ?? 0) + 1)
      }
    }
    return counts
  }
  const today = countOf(todaySet)
  const list = [...today.entries()]
    .map(([label, count]) => ({ label, count }))
    .sort((a, b) => b.count - a.count)
  if (prevSet == null || prevSet.size === 0) {
    return list.map(x => ({ ...x, delta: undefined }))
  }
  const prev = countOf(prevSet)
  const prevRank = new Map(
    [...prev.entries()].sort((a, b) => b[1] - a[1]).map(([label], i) => [label, i]),
  )
  return list.map((x, i) => ({
    ...x,
    delta: prevRank.has(x.label) ? prevRank.get(x.label)! - i : undefined,
  }))
}
