// 财务趋势的纯逻辑（M116，无 React/网络依赖，node:test 直测）。
//
// 核心口径问题：A 股财务报表是**年初至今累计值**——2026-09-30 的营收 1309.7 亿
// 是「前三季度累计」，2026-06-30 的 907 亿是「半年累计」。把它们直接排成曲线
// 会呈现一个虚假的「季度间剧烈下滑」（累计值单调递增，斜率骗人）。
//
// 正确做法：单季还原 = 同一财年内依次差分：
//   Q1单季 = Q1累计
//   Q2单季 = H1累计 − Q1累计
//   Q3单季 = 9M累计 − H1累计
//   Q4单季 = 年报累计 − 9M累计
// 差分前提是**基期在位**（同一 fiscal_year 的上一累计期存在且有值）；缺基期
// 就返回 null，绝不拿「0」或「上一财年同期」顶替——那是编数。

export interface IncomeRowLike {
  period_end?: string | null
  revenue?: number | string | null
  net_income?: number | string | null
  basic_eps?: number | string | null
}

export interface QuarterPoint {
  /** 期次标签，如 2026Q3 */
  label: string
  fiscalYear: number
  quarter: 1 | 2 | 3 | 4
  /** 累计营收（元，原值） */
  cumRevenue: number | null
  /** 单季营收（元）；基期缺失 → null */
  quarterRevenue: number | null
  /** 单季归母净利（元，net_income 口径）；基期缺失 → null */
  quarterNetIncome: number | null
}

function num(v: unknown): number | null {
  if (typeof v === 'number' && Number.isFinite(v)) return v
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v)
    return Number.isFinite(n) ? n : null
  }
  return null
}

/** 'YYYY-MM-DD' → {year, quarter}（财年按自然年，季末月份 03/06/09/12）。 */
export function parsePeriod(periodEnd: string | null | undefined): { year: number; quarter: 1 | 2 | 3 | 4 } | null {
  if (!periodEnd) return null
  const m = /^(\d{4})-(\d{2})-(\d{2})/.exec(periodEnd)
  if (!m) return null
  const year = Number(m[1])
  const month = Number(m[2])
  if (month === 3) return { year, quarter: 1 }
  if (month === 6) return { year, quarter: 2 }
  if (month === 9) return { year, quarter: 3 }
  if (month === 12) return { year, quarter: 4 }
  return null
}

/**
 * 行集 → 单季序列（按时间升序）。只保留能解析出季末的行；同一 (财年,季) 重复时
 * 取首个（数据面按 announce 去重前可能出现修订行，取首即「先到为准」，不平均）。
 */
export function toQuarterly(rows: IncomeRowLike[] | null | undefined): QuarterPoint[] {
  const cum = new Map<string, { year: number; quarter: 1 | 2 | 3 | 4; rev: number | null; ni: number | null }>()
  for (const r of rows ?? []) {
    const p = parsePeriod(r.period_end)
    if (!p) continue
    const key = `${p.year}Q${p.quarter}`
    if (cum.has(key)) continue
    cum.set(key, { year: p.year, quarter: p.quarter, rev: num(r.revenue), ni: num(r.net_income) })
  }
  const keys = [...cum.keys()].sort((a, b) => {
    const A = cum.get(a)!
    const B = cum.get(b)!
    return A.year - B.year || A.quarter - B.quarter
  })
  return keys.map((key) => {
    const cur = cum.get(key)!
    let quarterRevenue: number | null = null
    let quarterNetIncome: number | null = null
    if (cur.quarter === 1) {
      quarterRevenue = cur.rev
      quarterNetIncome = cur.ni
    } else {
      const prev = cum.get(`${cur.year}Q${cur.quarter - 1}`)
      // 基期必须在位；缺失不推算（不拿 0 或跨年同期顶替）
      if (cur.rev != null && prev?.rev != null) quarterRevenue = cur.rev - prev.rev
      if (cur.ni != null && prev?.ni != null) quarterNetIncome = cur.ni - prev.ni
    }
    return {
      label: key,
      fiscalYear: cur.year,
      quarter: cur.quarter,
      cumRevenue: cur.rev,
      quarterRevenue,
      quarterNetIncome,
    }
  })
}

/** 最近 n 个单季（升序），末尾为最新。 */
export function latestQuarters(rows: IncomeRowLike[] | null | undefined, n = 8): QuarterPoint[] {
  const all = toQuarterly(rows)
  return all.slice(Math.max(0, all.length - n))
}

/** 元 → 亿元；null 透传（不补 0）。 */
export function toYi(v: number | null | undefined): number | null {
  if (v == null || !Number.isFinite(v)) return null
  return v / 1e8
}

/**
 * 带符号的亿元文案：正数冠 "+"、负数自带 "-"、0 不冠号（"0.0 亿"）、null → "—"。
 * 不补 0：现金流缺项就是缺项，不是「零现金流入」。
 */
export function fmtSignedYi(v: number | null | undefined, digits = 1): string {
  const yi = toYi(v ?? null)
  if (yi == null) return '—'
  const body = Math.abs(yi).toFixed(digits)
  if (yi > 0) return `+${body} 亿`
  if (yi < 0) return `-${body} 亿`
  return `${body} 亿`
}

/**
 * 五维财务指标值的显示收敛：上游 `value` 是**字符串**且小数位不定
 * （"1.95948900" / "4.7625" / "713.4505"），原样渲染既难看又暗示虚假精度。
 * 可解析为有限数 → 固定两位小数；不可解析 → **原样返回**（不猜、不丢信息）。
 * 不做单位换算：上游指标表只给名称不给单位（同比/比率为百分数、周转/倍数为
 * 倍数），猜错的 "%" 就是编造事实。
 */
export function fmtIndicatorValue(v: string | number | null | undefined): string {
  if (v == null) return '—'
  const n = typeof v === 'number' ? v : Number(String(v).trim())
  if (!Number.isFinite(n)) return String(v)
  return n.toFixed(2)
}
