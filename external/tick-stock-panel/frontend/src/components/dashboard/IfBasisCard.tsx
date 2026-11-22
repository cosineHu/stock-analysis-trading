/**
 * 股指期货卡（M82 桌面适配: wangwang-etf「IF 股指期货板块」吸收件）——
 * IF 主力快照 + 沪深300 基差（点/百分比，贴水/升水）+ 活跃度。
 * 数据面 /api/futures/if-brief（fail-closed + last-good，stale 如实标注）。
 * 无持仓量面（东财 get 不提供，如实注明）。
 */
import { useQuery } from '@tanstack/react-query'
import { api } from '@/lib/api'
import { pctClass } from './shared'

const fmtYi = (v: number | null | undefined): string => {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${v.toFixed(0)}亿`
}

export function IfBasisCard() {
  const q = useQuery({
    queryKey: ['futures-if-brief'],
    queryFn: api.futuresIfBrief,
    staleTime: 30_000,
    refetchInterval: 60_000,
  })
  const d = q.data
  const basisState = d?.basis?.state
  const basisTone =
    basisState === '贴水' ? 'text-bull' : basisState === '升水' ? 'text-bear' : 'text-muted'

  return (
    <div className="flex h-full flex-col gap-1.5">
      {q.isLoading ? (
        <div className="flex flex-1 items-center justify-center text-xs text-muted">加载期货面…</div>
      ) : q.isError ? (
        <div className="flex flex-1 items-center justify-center text-xs text-bear">{String(q.error).slice(0, 60)}</div>
      ) : d && !d.available ? (
        <div className="flex flex-1 items-center justify-center text-xs text-muted">{d.note ?? '期货面暂不可用'}</div>
      ) : d?.available ? (
        <>
          <div className="flex items-baseline gap-2">
            <span className="text-xl font-medium text-foreground">{d.if?.price?.toFixed(1) ?? '—'}</span>
            <span className={`font-mono text-xs ${d.if?.change_pct != null ? pctClass(d.if.change_pct) : 'text-muted'}`}>
              {d.if?.change_pct != null
                ? `${d.if.change_pct > 0 ? '+' : ''}${d.if.change_pct.toFixed(2)}%`
                : '—'}
            </span>
            <span className="ml-auto text-[9px] text-muted">
              {d.stale ? '缓存值 · ' : ''}{d.quoted_at ?? ''}
            </span>
          </div>
          <div className="rounded bg-base/60 px-2 py-1.5">
            <div className="flex items-center justify-between">
              <span className="text-[10px] text-secondary">期现基差（IF − 沪深300）</span>
              <span className={`text-[11px] font-medium ${basisTone}`}>{basisState ?? '—'}</span>
            </div>
            <div className="mt-0.5 flex items-baseline justify-between font-mono">
              <span className="text-lg text-foreground">
                {d.basis?.points != null
                  ? `${d.basis.points > 0 ? '+' : ''}${d.basis.points.toFixed(2)}`
                  : '—'}
              </span>
              <span className={`text-xs ${basisTone}`}>
                {d.basis?.pct != null
                  ? `${d.basis.pct > 0 ? '+' : ''}${d.basis.pct.toFixed(2)}%`
                  : '—'}
              </span>
            </div>
          </div>
          <div className="grid grid-cols-2 gap-1.5 text-[10px]">
            <div className="rounded bg-base/60 px-2 py-1">
              <p className="text-[9px] text-muted">IF 当日</p>
              <p className="font-mono text-secondary">
                量 {d.if?.volume != null ? d.if.volume.toLocaleString('zh-CN') : '—'} 手
              </p>
              <p className="font-mono text-secondary">额 {fmtYi(d.if?.amount_yi)}</p>
            </div>
            <div className="rounded bg-base/60 px-2 py-1">
              <p className="text-[9px] text-muted">沪深300</p>
              <p className="font-mono text-secondary">{d.csi300?.price?.toFixed(2) ?? '—'}</p>
              <p className={`font-mono ${d.csi300?.change_pct != null ? pctClass(d.csi300.change_pct) : 'text-muted'}`}>
                {d.csi300?.change_pct != null
                  ? `${d.csi300.change_pct > 0 ? '+' : ''}${d.csi300.change_pct.toFixed(2)}%`
                  : '—'}
              </p>
            </div>
          </div>
          {d.activity_window?.amount_sum_yi != null && (
            <p className="text-[9px] leading-tight text-muted">
              近 {d.activity_window.days ?? 5} 日合计：量{' '}
              {d.activity_window.volume_sum?.toLocaleString('zh-CN')} 手 · 额{' '}
              {fmtYi(d.activity_window.amount_sum_yi)}
            </p>
          )}
          {d.basis_percentile && Object.keys(d.basis_percentile).length > 0 && (
            <p className="text-[9px] leading-tight text-muted">
              基差分位（近 N 期同窗比较，0=最贴水）：
              {Object.entries(d.basis_percentile).map(([k, v]) => ` T${k.slice(1)} ${v.pct ?? '—'}%`).join(' ·')}
            </p>
          )}
          <p className="mt-auto text-[9px] leading-tight text-muted">
            基差 = IF 主力 − 沪深300 实时 · 东财口径 · 无持仓量面（上游不提供）
          </p>
        </>
      ) : null}
    </div>
  )
}
