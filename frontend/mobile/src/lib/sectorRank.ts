// 板块领涨/领跌排序（M69）——投资科学「行业/概念涨跌榜」形态的纯函数层
// （无 fetch/DOM 依赖，node:test 直测）。数据面 = /api/heatmap/sectors
//（板块名 + 涨跌幅）；member_count/top_gainer 本部署缺源 → 不在榜内呈现
//（缺=键缺，ADR-0003）。退化响应（degraded=true）sectors 为空 → 空数组如实。

export interface SectorRankRow {
  name: string
  changePct: number
}

/**
 * 板块按涨跌幅排序取 TopN。direction=up 降序（领涨）/ down 升序（领跌）；
 * change_pct 缺失/非有限数的板块不参榜（不造 0%）。并列按入参原序（稳定）。
 */
export function topSectors(
  sectors: readonly { name: string; change_pct: number | null }[],
  opts: { direction: 'up' | 'down'; topN?: number },
): SectorRankRow[] {
  const topN = opts.topN ?? 10
  const valid = sectors
    .filter(s => s.change_pct != null && Number.isFinite(s.change_pct))
    .map(s => ({ name: s.name, changePct: s.change_pct as number }))
  valid.sort((a, b) => (opts.direction === 'up' ? b.changePct - a.changePct : a.changePct - b.changePct))
  return valid.slice(0, topN)
}
