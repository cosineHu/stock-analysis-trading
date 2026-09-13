import { useMemo } from 'react'
import { useNavigate, Link } from 'react-router-dom'
import { useQuery } from '@tanstack/react-query'
import { SpinLoading } from 'antd-mobile'
import { QUOTE_REFRESH_MS, klineApi, quotePct, watchApi, watchQK } from '../api/watch'
import { fmtPct, fmtPrice, pctTone } from '../lib/format'

// 看盘页（/watch，tab2；stock-detail-groups 票改造）：
//  - 关注标的快照卡：GET /api/watchlist（列表序）∪ GET /api/watchlist/quotes（15s 轮询；
//    实时快照缺失自动回退日线口径 source=daily）——卡片如实渲染「—」。
//  - 点卡片 → /stock-detail?symbol= 聚合详情页（K 线 + 技术指标 + 概念热度同页；
//    本页原 K 线子视图与「详情」二层跳转已合并移除，KlinePanel 抽至 components 共享）。
//  - 红涨绿跌（bull/bear，A 股语义），色值与 lib/format.ts 口径一致。

export default function WatchPage() {
  const navigate = useNavigate()
  return (
    <div className="space-y-2.5">
      <div className="flex justify-end">
        <Link to="/watchlist" className="text-[11px] text-sky-400 underline-offset-2">
          分组管理 →
        </Link>
      </div>
      <QuoteCards onOpen={symbol => navigate(`/stock-detail?symbol=${encodeURIComponent(symbol)}`)} />
    </div>
  )
}

// ------------------------------------------------------------ 快照卡列表

function QuoteCards({ onOpen }: { onOpen: (symbol: string) => void }) {
  const entriesQ = useQuery({ queryKey: watchQK.entries, queryFn: watchApi.list })
  const quotesQ = useQuery({
    queryKey: watchQK.quotes,
    queryFn: watchApi.quotes,
    refetchInterval: QUOTE_REFRESH_MS,
  })
  const entries = useMemo(() => entriesQ.data?.symbols ?? [], [entriesQ.data])
  const quoteBy = useMemo(
    () => new Map((quotesQ.data?.quotes ?? []).map(q => [q.symbol, q])),
    [quotesQ.data],
  )
  // 名称：Quote.name（快照源）优先，缺位回退 instruments 名称表（POST names 裸数组）
  const symbolKey = entries.map(e => e.symbol).join(',')
  const namesQ = useQuery({
    queryKey: ['instruments', 'names', symbolKey],
    queryFn: () => klineApi.names(entries.map(e => e.symbol)),
    enabled: entries.length > 0,
  })
  const nameOf = (symbol: string): string | null =>
    quoteBy.get(symbol)?.name ?? namesQ.data?.names?.[symbol] ?? null

  if (entriesQ.isError || quotesQ.isError) {
    return (
      <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-8 text-center text-sm text-red-400">
        {(entriesQ.error ?? quotesQ.error)?.message ?? '行情加载失败'}
      </div>
    )
  }
  if (entriesQ.isPending) {
    return (
      <div className="flex justify-center py-16">
        <SpinLoading color="primary" />
      </div>
    )
  }
  if (entries.length === 0) {
    return (
      <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-8 text-center text-sm text-slate-500">
        还没有关注的标的，
        <Link to="/watchlist" className="text-sky-400 underline-offset-2 hover:underline">
          去自选页添加
        </Link>
      </div>
    )
  }
  return (
    <div className="flex flex-col gap-2.5">
      {entries.map(e => {
        const q = quoteBy.get(e.symbol)
        const chg = quotePct(q)
        return (
          <button
            key={e.symbol}
            type="button"
            onClick={() => onOpen(e.symbol)}
            className="w-full rounded-xl border border-slate-800 bg-slate-900/60 px-3.5 py-3 text-left transition-colors active:bg-slate-800/70"
          >
            <div className="flex items-start justify-between gap-3">
              <div className="min-w-0">
                <div className="truncate text-sm font-medium text-slate-100">
                  {nameOf(e.symbol) ?? '—'}
                </div>
                <div className="mt-0.5 font-mono text-xs text-slate-500">{e.symbol}</div>
                <div className="mt-1.5 text-[11px] text-slate-600">
                  昨收 <span className="font-mono tabular-nums">{fmtPrice(q?.close)}</span>
                </div>
              </div>
              <div className="shrink-0 text-right">
                <div className={`font-mono text-lg tabular-nums ${pctTone(chg)}`}>
                  {fmtPrice(q?.price)}
                </div>
                <div
                  className={`mt-1 inline-block rounded-md bg-slate-800/60 px-1.5 py-0.5 font-mono text-xs tabular-nums ${pctTone(chg)}`}
                >
                  {fmtPct(chg)}
                </div>
              </div>
            </div>
          </button>
        )
      })}
    </div>
  )
}
