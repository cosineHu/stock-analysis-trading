// 守护档案汇总（M107 移动端只读镜像的纯逻辑面）。
//
// 为什么单独成文件：/api/backtest/guardian/overview 的 items 是全局档案池的
// 投影（M107：池子全局单份，写面 ADMIN、读面登录即可）。移动端只呈现
// **状态分布 + 告警数**，不呈现写操作（adopt/drop/rerun 留桌面）。
//
// 零编造纪律（ADR-0003）：未知 status 不并进任何已知档，单独进 `unknown`
// 计数；缺 items / 非数组 → 全部 0 而不是造 4 档空壳之外的东西。

export const GUARDIAN_STATUSES = ['pending', 'healthy', 'watch', 'retired'] as const
export type GuardianStatus = (typeof GUARDIAN_STATUSES)[number]

export interface GuardianProfileLite {
  strategy_id?: string
  /** 后端枚举 pending/healthy/watch/retired；未知形态原样进 unknown */
  status?: string
  /** alert = 连续 ≥2 次 watch（后端 GuardianCheckPolicy 现算） */
  alert?: boolean
}

export interface GuardianSummary {
  total: number
  pending: number
  healthy: number
  watch: number
  retired: number
  /** status 不在四档内的档案数（如实计，不猜测归入某档） */
  unknown: number
  /** alert=true 的档案数（后端已算好，前端不复算 watch 连击） */
  alerts: number
}

/**
 * 档案数组 → 状态分布。`items` 缺省/非数组/含非对象条目时如实跳过，
 * 不抛错（页面在权限/网络降级时不至于整块空白）。
 */
export function summarizeProfiles(items: unknown): GuardianSummary {
  const out: GuardianSummary = {
    total: 0, pending: 0, healthy: 0, watch: 0, retired: 0, unknown: 0, alerts: 0,
  }
  if (!Array.isArray(items)) {
    return out
  }
  for (const raw of items) {
    if (raw == null || typeof raw !== 'object') {
      continue
    }
    const item = raw as GuardianProfileLite
    out.total += 1
    const status = typeof item.status === 'string' ? item.status : ''
    if ((GUARDIAN_STATUSES as readonly string[]).includes(status)) {
      out[status as GuardianStatus] += 1
    } else {
      out.unknown += 1
    }
    if (item.alert === true) {
      out.alerts += 1
    }
  }
  return out
}

/** 状态徽章色（与 LabPage 其它徽章同族；未知/缺省走灰）。 */
export function statusClass(status: string | undefined): string {
  switch (status) {
    case 'healthy':
      return 'bg-emerald-500/15 text-emerald-400'
    case 'watch':
      return 'bg-amber-500/15 text-amber-400'
    case 'retired':
      return 'bg-slate-500/15 text-slate-400'
    case 'pending':
      return 'bg-sky-500/15 text-sky-400'
    default:
      return 'bg-slate-700/40 text-slate-400'
  }
}