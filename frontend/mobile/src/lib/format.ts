// 价格 / 涨跌幅格式化 + A 股语义色（红涨绿跌）——镜像桌面 lib/format.ts 口径
// （external/tick-stock-panel/frontend/src/lib/format.ts）。
// 与桌面版的唯一差异：本仓后端 pct/change_pct 已是百分数
// （SnapshotQuote.deriveChangePct = (last-prev)/prev*100），此处不再 *100。
// 缺料（null/NaN）一律显示「—」，不补零（ADR-0003：不臆造行情）。

export function fmtPrice(v: number | null | undefined, digits = 2): string {
  if (v == null || Number.isNaN(v)) return '—'
  return v.toFixed(digits)
}

/** v 为百分数（2.35 = +2.35%），带符号两位小数 */
export function fmtPct(v: number | null | undefined, digits = 2): string {
  if (v == null || Number.isNaN(v)) return '—'
  return `${v > 0 ? '+' : ''}${v.toFixed(digits)}%`
}

/** 涨跌语义色 class：bull=红（涨）/ bear=绿（跌）；0 与缺料中性灰 */
export function pctTone(v: number | null | undefined): string {
  if (v == null || Number.isNaN(v) || v === 0) return 'text-slate-400'
  return v > 0 ? 'text-red-400' : 'text-emerald-400'
}
