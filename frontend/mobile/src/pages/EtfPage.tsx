import { useMemo, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Search } from 'lucide-react'
import { Popup, PullToRefresh, SpinLoading } from 'antd-mobile'
import { etfApi } from '../api/etf'
import type { EtfBoardRow } from '../api/etf'
import { fundApi } from '../api/fund'
import { klineApi } from '../api/watch'
import { fmtPrice } from '../lib/format'

// ETF 看板页（mobile-etf 票）：桌面 custom/etf 看板的移动形态。
// 数据面 = GET /api/etf/board（纯本地投影，零外呼）：instruments_etf 目录 ×
// kline_etf_enriched 最新分区。行情缺 → close/change_pct null（「—」不补零，
// ADR-0003 前端镜像）。
// 交互：搜索（名称/代码）+ 排序切换（涨跌幅降/升 + 成交额降）+ 展示前 100
// （总数注明）。口径：change_pct 是百分数（后端原样），红涨绿跌 A 股语义。
// 行详情（M39 收编，原「留桌面」）：点行弹 Popup——实时快照复用
// /api/fund/snapshot 场内档（桌面 etf 扩展同款复用，M32 FlowTest 锚过）+
// 近 30 日K（/api/kline/daily 面路由，桌面 etf 同款）。覆盖率条留桌面。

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
  const [detail, setDetail] = useState<EtfBoardRow | null>(null)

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
        {q_.isPending
          ? '数据日加载中…'
          : `数据日 ${q_.data?.as_of ?? '—'} · 共 ${q_.data?.total ?? 0} 只`
            + (synced > 0 ? `（${synced} 只已有行情）` : '（暂无行情数据）')}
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
        {rows.slice(0, TOP_N).map(r => <RowCard key={r.symbol} row={r} onOpen={() => setDetail(r)} />)}
      </ul>
      {rows.length > TOP_N && (
        <p className="mt-2 text-center text-[10px] text-slate-600">仅显示前 {TOP_N} 只（共 {rows.length} 只匹配）</p>
      )}

      <p className="mt-3 px-1 text-[10px] leading-relaxed text-slate-600">
        看板为已同步数据的真实视图：目录有而行情缺的标的如实显示「—」（不补零）。点行看日K / 实时快照；覆盖率条请用桌面端。
      </p>
      <EtfDetailPopup row={detail} onClose={() => setDetail(null)} />
    </PullToRefresh>
  )
}

function RowCard({ row, onOpen }: { row: EtfBoardRow; onOpen: () => void }) {
  return (
    <li
      className="flex items-center justify-between rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2.5 active:bg-slate-800/60"
      onClick={onOpen}
    >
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

/** M39 行详情：快照头（/api/fund/snapshot 场内档实时）+ 近 30 日K 列表
 *  （/api/kline/daily 面路由）——桌面 etf 扩展同款双端点。null 如实：
 *  快照 degraded/缺 → 用看板口径并注明；日K 空 → 如实空态。 */
function EtfDetailPopup({ row, onClose }: { row: EtfBoardRow | null; onClose: () => void }) {
  const open = row != null
  const symbol = row?.symbol ?? ''
  const snapQ = useQuery({
    queryKey: ['etf-detail', 'snap', symbol],
    queryFn: () => fundApi.snapshot(symbol),
    enabled: open,
    staleTime: 60_000,
  })
  const klineQ = useQuery({
    queryKey: ['etf-detail', 'kline', symbol],
    queryFn: () => klineApi.daily(symbol, 30),
    enabled: open,
  })
  const snap = snapQ.data?.snapshot ?? null
  const points = [...(klineQ.data?.rows ?? [])].reverse() // 最新在前

  return (
    <Popup visible={open} onMaskClick={onClose} bodyStyle={{ maxHeight: '72vh', overflowY: 'auto' }}>
      {row && (
        <div className="p-4">
          <div className="flex items-baseline justify-between">
            <div className="min-w-0">
              <p className="truncate text-sm font-semibold text-slate-100">{row.name}</p>
              <p className="mt-0.5 font-mono text-[10px] text-slate-600">{row.symbol}</p>
            </div>
            <button type="button" onClick={onClose} className="text-xs text-slate-500">关闭</button>
          </div>

          {/* 快照头：实时档优先，缺/降级 → 看板口径并注明（不冒充实时） */}
          {snapQ.isError ? (
            <p className="mt-2 rounded-lg border border-rose-500/30 bg-rose-500/10 p-2 text-xs text-rose-400">
              快照加载失败：{snapQ.error?.message ?? '未知错误'}
            </p>
          ) : snap != null ? (
            <div className="mt-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <div className="flex items-baseline gap-2">
                <p className={`font-mono text-2xl font-semibold ${snap.price_change_ratio_pct != null && snap.price_change_ratio_pct > 0 ? 'text-red-400' : snap.price_change_ratio_pct != null && snap.price_change_ratio_pct < 0 ? 'text-emerald-400' : 'text-slate-100'}`}>
                  {snap.last_price ?? '—'}
                </p>
                <PctCell v={snap.price_change_ratio_pct ?? null} />
              </div>
              <div className="mt-2 grid grid-cols-4 gap-2 text-center text-[10px] text-slate-500">
                <div><p>高</p><p className="mt-0.5 font-mono text-xs text-slate-300">{fmtPrice(snap.high_price)}</p></div>
                <div><p>低</p><p className="mt-0.5 font-mono text-xs text-slate-300">{fmtPrice(snap.low_price)}</p></div>
                <div><p>开盘</p><p className="mt-0.5 font-mono text-xs text-slate-300">{fmtPrice(snap.open_price)}</p></div>
                <div><p>昨收</p><p className="mt-0.5 font-mono text-xs text-slate-300">{fmtPrice(snap.prev_price)}</p></div>
              </div>
            </div>
          ) : (
            <div className="mt-3 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <div className="flex items-baseline gap-2">
                <p className="font-mono text-2xl font-semibold text-slate-100">{fmtPrice(row.close)}</p>
                <PctCell v={row.change_pct} />
                <span className="ml-auto text-[10px] text-slate-600">看板口径</span>
              </div>
              {(snapQ.data?.degraded || snapQ.data?.note) && (
                <p className="mt-2 text-[10px] text-amber-400">{snapQ.data?.note ?? '实时快照暂缺'}</p>
              )}
            </div>
          )}

          {/* 近 30 日K（最新在前） */}
          <p className="mt-4 mb-1.5 px-1 text-xs font-medium tracking-wider text-slate-500">日K 近 30 日</p>
          {klineQ.isPending ? (
            <div className="flex items-center gap-2 py-3 text-xs text-slate-400">
              <SpinLoading style={{ '--size': '18px' }} /> 加载中…
            </div>
          ) : klineQ.isError ? (
            <p className="rounded-lg border border-rose-500/30 bg-rose-500/10 p-2 text-xs text-rose-400">
              日K 加载失败：{klineQ.error?.message ?? '未知错误'}
            </p>
          ) : points.length === 0 ? (
            <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-3 text-center text-xs text-slate-500">
              暂无日K 数据（同步后在「数据同步」拉取）
            </p>
          ) : (
            <div className="max-h-64 space-y-1 overflow-y-auto rounded-xl border border-slate-800 bg-slate-900/60 p-2">
              {points.map(p => (
                <div key={p.date} className="flex items-center px-1.5 py-1 text-xs">
                  <span className="font-mono text-slate-400">{p.date}</span>
                  <span className="ml-4 font-mono text-slate-200">{fmtPrice(p.close)}</span>
                  <span className="ml-auto w-16 text-right"><PctCell v={p.change_pct ?? null} /></span>
                  <span className="ml-4 w-14 text-right font-mono text-[10px] text-slate-600">
                    {p.volume != null ? fmtAmount(p.volume) : '—'}
                  </span>
                </div>
              ))}
            </div>
          )}
        </div>
      )}
    </Popup>
  )
}
