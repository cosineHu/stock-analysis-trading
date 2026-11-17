import { useMemo, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Search } from 'lucide-react'
import { PullToRefresh, SpinLoading } from 'antd-mobile'
import { etfApi } from '../api/etf'
import type { EtfBoardRow } from '../api/etf'
import { fmtPrice } from '../lib/format'

// ETF 看板页（mobile-etf 票）：桌面 custom/etf 看板的移动形态。
// 数据面 = GET /api/etf/board（纯本地投影，零外呼）：instruments_etf 目录 ×
// kline_etf_enriched 最新分区。行情缺 → close/change_pct null（「—」不补零，
// ADR-0003 前端镜像）。
// 交互：搜索（名称/代码）+ 排序切换（涨跌幅降/升 + 成交额降）+ 展示前 100
// （总数注明）。口径：change_pct 是百分数（后端原样），红涨绿跌 A 股语义。
// 行详情（日K/实时快照）与覆盖率条留桌面；点行不做详情跳转（详情页为个股
// 聚合面，ETF 走桌面看板行详情更完整）。

type SortKey = 'pct_desc' | 'pct_asc' | 'amount_desc'

const SORT_OPTIONS: { key: SortKey; label: string }[] = [
  { key: 'pct_desc', label: '涨幅↓' },
  { key: 'pct_asc', label: '涨幅↑' },
  { key: 'amount_desc', label: '成交额↓' },
]

const TOP_N = 100

function fmtAmount(v: number | null): string {
  if (v == null || Number.isNaN(v)) return '—'
  if (v >= 1e8) return `${(v / 1e8).toFixed(2)}亿`
  if (v >= 1e4) return `${(v / 1e4).toFixed(0)}万`
  return String(Math.round(v))
}

function PctCell({ v }: { v: number | null }) {
  if (v == null || Number.isNaN(v)) return <span className="font-mono text-[13px] text-slate-500">—</span>
  const tone = v > 0 ? 'text-red-400' : v < 0 ? 'text-emerald-400' : 'text-slate-400'
  return (
    <span className={`font-mono text-[13px] ${tone}`}>
      {v > 0 ? '+' : ''}{v.toFixed(2)}%
    </span>
  )
}

export default function EtfPage() {
  const [q, setQ] = useState('')
  const [sort, setSort] = useState<SortKey>('pct_desc')

  const q_ = useQuery({ queryKey: ['etf-board'], queryFn: etfApi.board, staleTime: 120_000 })

  const rows = useMemo(() => {
    const all = q_.data?.rows ?? []
    const kw = q.trim().toLowerCase()
    const filtered = kw
      ? all.filter(r => `${r.symbol} ${r.name}`.toLowerCase().includes(kw))
      : all
    const sorted = [...filtered]
    sorted.sort((a, b) => {
      if (sort === 'pct_desc') return (b.change_pct ?? -Infinity) - (a.change_pct ?? -Infinity)
      if (sort === 'pct_asc') return (a.change_pct ?? Infinity) - (b.change_pct ?? Infinity)
      return (b.amount ?? -Infinity) - (a.amount ?? -Infinity)
    })
    return sorted
  }, [q_.data, q, sort])

  const synced = (q_.data?.rows ?? []).filter(r => r.change_pct != null).length

  return (
    <PullToRefresh onRefresh={async () => { await q_.refetch() }}>
      <div className="mb-2 flex items-center gap-2 rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2">
        <Search size={14} className="shrink-0 text-slate-500" />
        <input
          value={q}
          onChange={e => setQ(e.target.value)}
          placeholder="搜索 ETF 名称 / 代码"
          className="min-w-0 flex-1 bg-transparent text-sm text-slate-100 outline-none placeholder:text-slate-600"
        />
      </div>

      <div className="mb-2 flex gap-1.5">
        {SORT_OPTIONS.map(o => (
          <button
            key={o.key}
            type="button"
            onClick={() => setSort(o.key)}
            className={`flex-1 rounded-lg border py-1.5 text-[11px] ${
              sort === o.key
                ? 'border-sky-500/50 bg-sky-500/20 text-sky-300'
                : 'border-slate-700 bg-slate-900/60 text-slate-400'
            }`}
          >
            {o.label}
          </button>
        ))}
      </div>

      <p className="mb-2 px-1 text-[11px] text-slate-500">
        数据日 {q_.data?.as_of ?? '—'} · 共 {q_.data?.total ?? 0} 只{synced > 0 ? `（${synced} 只已有行情）` : '（暂无行情数据）'}
        {q || sort !== 'pct_desc' ? ` · 筛出 ${rows.length}` : ''}
      </p>

      {q_.isPending && <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>}
      {q_.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {q_.error?.message ?? '加载失败'}
        </p>
      )}
      {q_.isSuccess && rows.length === 0 && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          无匹配 ETF · 换个关键词（数据日同步后在「数据同步」拉取）
        </p>
      )}

      <ul className="space-y-1.5">
        {rows.slice(0, TOP_N).map(r => <RowCard key={r.symbol} row={r} />)}
      </ul>
      {rows.length > TOP_N && (
        <p className="mt-2 text-center text-[10px] text-slate-600">仅显示前 {TOP_N} 只（共 {rows.length} 只匹配）</p>
      )}

      <p className="mt-3 px-1 text-[10px] leading-relaxed text-slate-600">
        看板为已同步数据的真实视图：目录有而行情缺的标的如实显示「—」（不补零）。行详情（日K/实时快照）请用桌面端。
      </p>
    </PullToRefresh>
  )
}

function RowCard({ row }: { row: EtfBoardRow }) {
  return (
    <li className="flex items-center justify-between rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2.5">
      <div className="min-w-0">
        <p className="truncate text-[13px] font-medium text-slate-100">{row.name}</p>
        <p className="mt-0.5 font-mono text-[10px] text-slate-600">{row.symbol}</p>
      </div>
      <div className="flex shrink-0 items-baseline gap-4 text-right">
        <span className="text-[10px] text-slate-500">
          额 <span className="font-mono text-slate-300">{fmtAmount(row.amount)}</span>
        </span>
        <span className="font-mono text-sm text-slate-100">{fmtPrice(row.close)}</span>
        <PctCell v={row.change_pct} />
      </div>
    </li>
  )
}
