/**
 * 板块资金流卡（M75 桌面适配: 投资科学「资金流入」列吸收件）——
 * 东财 push2 clist f62 排行（行业/概念 × 主力净流入 TopN）。数据面
 * /api/overview/sector-flow（后端 fail-closed，available=false 空态如实）。
 * 东财 BK 板块体系与 THS 板块口径不同源——卡内注明。
 */
import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { api } from '@/lib/api'
import { pctClass } from './shared'

const fmtYi = (v: number | null | undefined): string => {
  if (v == null || !Number.isFinite(v)) return '—'
  const yi = v / 1e8
  return `${yi > 0 ? '+' : ''}${yi.toFixed(2)}亿`
}

export function BoardFlowCard() {
  const [tag, setTag] = useState<'industry' | 'concept'>('industry')
  const q = useQuery({
    queryKey: ['sector-flow', tag],
    queryFn: () => api.sectorFlowRank(tag, 10),
    staleTime: 60_000,
  })
  const rows = q.data?.rows ?? []

  return (
    <div className="flex h-full flex-col">
      <div className="mb-1.5 flex items-center gap-1.5">
        {(['industry', 'concept'] as const).map(t => (
          <button
            key={t}
            onClick={() => setTag(t)}
            className={`rounded px-2 py-0.5 text-[10px] transition-colors ${
              tag === t ? 'bg-accent/20 text-accent' : 'text-muted hover:text-foreground'
            }`}
          >
            {t === 'industry' ? '行业' : '概念'}
          </button>
        ))}
        <span className="ml-auto text-[9px] text-muted">东财口径</span>
      </div>
      {q.isLoading ? (
        <div className="flex flex-1 items-center justify-center text-xs text-muted">加载资金流…</div>
      ) : q.isError ? (
        <div className="flex flex-1 items-center justify-center text-xs text-bear">{String(q.error).slice(0, 60)}</div>
      ) : rows.length === 0 ? (
        <div className="flex flex-1 items-center justify-center text-xs text-muted">资金流数据不可用（数据源未就绪）</div>
      ) : (
        <div className="flex-1 space-y-0.5 overflow-y-auto">
          {rows.map((r, i) => (
            <div key={r.code} className="flex items-center gap-1.5 text-[11px]">
              <span className="w-4 shrink-0 text-right font-mono text-[9px] text-muted">{i + 1}</span>
              <span className="min-w-0 flex-1 truncate">{r.name}</span>
              <span className={`shrink-0 font-mono text-[10px] ${r.change_pct != null ? pctClass(r.change_pct) : 'text-muted'}`}>
                {r.change_pct != null ? `${r.change_pct > 0 ? '+' : ''}${r.change_pct.toFixed(2)}%` : '—'}
              </span>
              <span
                className={`w-16 shrink-0 text-right font-mono text-[10px] ${
                  r.main_net == null ? 'text-muted' : r.main_net > 0 ? 'text-bull' : 'text-bear'
                }`}
              >
                {fmtYi(r.main_net)}
              </span>
              <span className="w-10 shrink-0 text-right font-mono text-[9px] text-muted">
                {r.main_net_ratio != null ? `${r.main_net_ratio.toFixed(1)}%` : '—'}
              </span>
            </div>
          ))}
        </div>
      )}
      <p className="mt-1 text-[9px] leading-tight text-muted">
        主力净流入（超大单+大单）· 东财板块体系与 THS 口径不同源
      </p>
    </div>
  )
}
