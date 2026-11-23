// M112 模拟盘净值曲线的纯逻辑（无 React/网络依赖，node:test 直测）。
//
// 口径纪律（零编造）：
// - nav 序列后端正序追加但**不保证**有序抵达（jsonl 追加 + 修复回放可能乱序），
//   这里显式按日期升序排——与 paperRounds.newestFirst 的「反转必须显式且被测」
//   同一条纪律。
// - benchmark_close 仅部分行有值（000300.SH 当日快照缺席时后端直接不给键）。
//   基准线只画「有值的点」，且 <2 个点不成线——不拿别的数冒充基准。
// - 两条线量纲不同（净值=元，基准=指数点），同图必须各自以**首点为基点 100**
//   重定基，否则账户曲线会被几千点的指数压成直线。重定基是呈现口径，
//   UI 文案必须写明「基点=100」，不冒充真实净值。

export interface NavRow {
  date: string
  nav: number
  benchmark_close?: number | null
}

/** 归一后的作图点：nav/bench 都已重定基为首点=100；bench=null 表示该日无基准值。 */
export interface NavChartPoint {
  date: string
  navIdx: number
  benchIdx: number | null
}

/**
 * 行集 → 作图点。过滤 nav 非有限数值的行（jsonl 半行/损坏行如实丢弃而不是整批拒），
 * 按日期升序；各序列以自身第一个有效值为基点 100。
 */
export function toNavPoints(rows: NavRow[]): NavChartPoint[] {
  const valid = rows
    .filter(r => typeof r.nav === 'number' && Number.isFinite(r.nav))
    .slice()
    .sort((a, b) => (a.date < b.date ? -1 : a.date > b.date ? 1 : 0))
  if (valid.length === 0) return []
  const base = valid[0].nav
  const firstBench = valid.find(r => typeof r.benchmark_close === 'number' && Number.isFinite(r.benchmark_close))
  const benchBase = firstBench?.benchmark_close
  return valid.map(r => ({
    date: r.date,
    navIdx: (r.nav / base) * 100,
    benchIdx:
      benchBase && typeof r.benchmark_close === 'number' && Number.isFinite(r.benchmark_close)
        ? (r.benchmark_close / benchBase) * 100
        : null,
  }))
}

export interface NavPaths {
  /** 账户净值折线 SVG path；不足 2 点 → null（一条线段都构不成） */
  main: string | null
  /** 基准折线；有效基准点 <2 → null（调用方据此不画图例） */
  bench: string | null
  /** 落在[minIdx,maxIdx]的重定基值域（两线联合），供 y 轴缩放与文案 */
  min: number
  max: number
}

/**
 * 点集 → SVG path（viewBox 坐标）。上下各留 padPx，值域联合缩放——
 * 基准线以真实相对位置呈现（它比账户平它就平），不与账户线各自缩放对齐。
 */
export function navPaths(points: NavChartPoint[], width: number, height: number, padPx = 6): NavPaths {
  if (points.length < 2) return { main: null, bench: null, min: 100, max: 100 }
  const vals: number[] = []
  for (const p of points) {
    vals.push(p.navIdx)
    if (p.benchIdx != null) vals.push(p.benchIdx)
  }
  let min = Math.min(...vals)
  let max = Math.max(...vals)
  if (min === max) {
    // 完全走平：人为撑开 1 个单位，否则除零退化为 NaN path
    min -= 0.5
    max += 0.5
  }
  const span = max - min
  const innerH = height - padPx * 2
  const innerW = width
  const x = (i: number) => (i / (points.length - 1)) * innerW
  const y = (v: number) => padPx + innerH - ((v - min) / span) * innerH
  const line = (get: (p: NavChartPoint) => number | null) => {
    const pts = points
      .map((p, i) => ({ v: get(p), i }))
      .filter((t): t is { v: number; i: number } => t.v != null)
    if (pts.length < 2) return null
    return pts.map((t, k) => `${k === 0 ? 'M' : 'L'}${x(t.i).toFixed(1)},${y(t.v).toFixed(1)}`).join(' ')
  }
  return {
    main: line(p => p.navIdx),
    bench: line(p => p.benchIdx),
    min,
    max,
  }
}
