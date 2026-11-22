import { useState } from 'react'
import { Link } from 'react-router-dom'
import { useQuery } from '@tanstack/react-query'
import { Search } from 'lucide-react'
import { SpinLoading } from 'antd-mobile'
import { klineApi } from '../api/watch'
import type { InstrumentSearchResult } from '../api/watch'

// 全局搜标的页（M70，投资科学 dock「搜索」形态的吸收）：任意 symbol/名称
// contains 过滤 → 点击直达个股详情。数据面 = /api/kline/instruments/search
//（本地目录，票19——此前移动端只在自选分组添加流程里消费，无全局入口）。

export default function SearchPage() {
  const [q, setQ] = useState('')
  const trimmed = q.trim()
  const q2 = useQuery({
    queryKey: ['instruments-search', trimmed],
    queryFn: () => klineApi.searchInstruments(trimmed, 20),
    enabled: trimmed.length >= 2,
    staleTime: 300_000,
  })
  const results = q2.data?.results ?? []

  return (
    <div>
      <div className="mb-3 flex items-center gap-2 rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2">
        <Search size={14} className="shrink-0 text-slate-500" />
        <input
          value={q}
          onChange={e => setQ(e.target.value)}
          placeholder="搜代码 / 名称（至少 2 字）"
          autoComplete="off"
          className="min-w-0 flex-1 bg-transparent text-sm text-slate-100 outline-none placeholder:text-slate-600"
        />
      </div>
      {trimmed.length < 2 ? (
        <p className="px-1 text-[11px] leading-relaxed text-slate-600">
          输入证券代码或名称关键字，从本地目录查找标的并直达详情页。
        </p>
      ) : q2.isPending ? (
        <div className="grid place-items-center py-10">
          <SpinLoading color="primary" />
        </div>
      ) : q2.isError ? (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {q2.error?.message ?? '搜索失败'}
        </p>
      ) : results.length === 0 ? (
        <p className="px-1 text-[11px] text-slate-500">本地目录无匹配标的</p>
      ) : (
        <ul className="space-y-1.5">
          {results.map((r: InstrumentSearchResult) => (
            <li key={r.symbol}>
              <Link
                to={`/stock-detail?symbol=${encodeURIComponent(r.symbol)}`}
                className="flex items-center gap-2 rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2.5 active:bg-slate-800"
              >
                <span className="min-w-0 truncate text-sm text-slate-100">{r.name || r.code}</span>
                <span className="ml-1 shrink-0 font-mono text-[10px] text-slate-500">{r.symbol}</span>
                <span className="ml-auto shrink-0 rounded border border-slate-700 px-1.5 py-0.5 text-[9px] text-slate-500">
                  {r.asset_type === 'etf' ? 'ETF' : '股票'}
                </span>
              </Link>
            </li>
          ))}
        </ul>
      )}
    </div>
  )
}
