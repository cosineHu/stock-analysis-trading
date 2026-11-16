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

// ===== UTC 时刻 → 北京时间（补记·三十九） =====

const CN_DATE_TIME_FMT = new Intl.DateTimeFormat('en-CA', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit',
  hourCycle: 'h23',
})

/** naive UTC 串 → Date；空/非法返回 null。naive 串按 UTC 解析，已带偏移的保持原样。 */
function parseUtcNaive(utcIso: string | null | undefined): Date | null {
  const raw = String(utcIso ?? '').trim()
  if (!raw) return null
  const d = new Date(/(?:Z|[+-]\d{2}:?\d{2})$/i.test(raw) ? raw : `${raw}Z`)
  return isNaN(d.getTime()) ? null : d
}

/**
 * UTC ISO 串（naive 或带 Z/偏移）→ 北京日期时间 'YYYY-MM-DD HH:mm:ss'；
 * 空/非法返回 ''。与桌面端 lib/format.ts 同实现——AI 日报/事件/热力等
 * 披露时刻此前 UTC 直显（03:35），与 content_html 本地呈现（11:35）双标。
 */
export function cnDateTimeFromUtc(utcIso: string | null | undefined): string {
  const d = parseUtcNaive(utcIso)
  if (!d) return ''
  const parts = CN_DATE_TIME_FMT.formatToParts(d)
  const pick = (type: string) => parts.find(p => p.type === type)?.value ?? ''
  return `${pick('year')}-${pick('month')}-${pick('day')} ${pick('hour')}:${pick('minute')}:${pick('second')}`
}
