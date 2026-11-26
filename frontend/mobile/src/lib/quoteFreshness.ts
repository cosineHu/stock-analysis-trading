// 报价新鲜度徽标（M148，后端 QuoteFreshness 的移动端投影）。
//
// 后端给每行报价附 `quote_freshness {state, message, ...}`：live = 实时、
// historical = 历史面/休盘（正常，不打扰）；其余状态是「用户该知道的异常」。
// 本模块把状态折成紧凑徽标，纯函数（node --test 可直测）。
import type { QuoteFreshnessState } from '../api/watch'

export interface FreshnessBadge {
  /** 短标签（2-4 字，行内徽标位） */
  label: string
  /** warn = 琥珀（延迟/过期）；muted = 灰（未开启/缺数据） */
  tone: 'warn' | 'muted'
  /** 悬停/长按说明（后端 message 原样） */
  title: string
}

/** 状态 → 短标签（live/historical 不产出徽标，不在表内）。 */
const LABELS: Record<string, { label: string; tone: 'warn' | 'muted' }> = {
  delayed: { label: '延迟', tone: 'warn' },
  stale: { label: '过期', tone: 'warn' },
  missing: { label: '无行情', tone: 'muted' },
  paused: { label: '暂停', tone: 'muted' },
  disabled: { label: '实时关', tone: 'muted' },
  unknown: { label: '待确认', tone: 'muted' },
}

/**
 * 行级新鲜度徽标：live/historical 或缺自述 → null（不占位）；未知状态 → 灰「待确认」
 * （后端新增状态时不静默吞掉，但也不猜语义）。
 */
export function freshnessBadge(
  freshness: QuoteFreshnessState | null | undefined,
): FreshnessBadge | null {
  if (!freshness || typeof freshness.state !== 'string') return null
  const state = freshness.state
  if (state === 'live' || state === 'historical') return null
  const known = LABELS[state]
  const label = known ?? { label: '待确认', tone: 'muted' as const }
  return { label: label.label, tone: label.tone, title: freshness.message || state }
}
