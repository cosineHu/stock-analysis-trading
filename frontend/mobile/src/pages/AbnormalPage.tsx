import { useMemo, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { PullToRefresh, Segmented, SpinLoading } from 'antd-mobile'
import { abnormalApi } from '../api/abnormal'
import type { AbnormalRow, IntradayRow } from '../api/abnormal'
import { fmtPrice, pctTone } from '../lib/format'

// 异动雷达页（mobile-abnormal 票）：桌面 custom/abnormal 双 tab 的移动形态。
// 盘中异动（intraday）：单日强异动股（涨停/炸板/新高/放量等信号标签）；
// 偏移异动（overview）：多窗口累计涨跌贴近交易所异动线（3d/10d/30d，
// closeness = |value|/threshold ≥1 触线）——status triggered/edge/watch。
// 全只读，零后端改动。数值口径：后端小数比例（0.2 = 20%），展示 *100。
// 缺料（null）如实「—」，不补零（ADR-0003）。

type Tab = 'intraday' | 'deviation'

const SIGNAL_META: Record<string, { label: string; cls: string }> = {
  limit_up: { label: '涨停', cls: 'text-red-400 bg-red-500/10 border-red-500/30' },
  broken: { label: '炸板', cls: 'text-orange-400 bg-orange-500/10 border-orange-500/30' },
  recovery: { label: '翘板', cls: 'text-cyan-400 bg-cyan-500/10 border-cyan-500/30' },
  limit_down: { label: '跌停', cls: 'text-emerald-400 bg-emerald-500/10 border-emerald-500/30' },
  new_high: { label: '60日新高', cls: 'text-amber-400 bg-amber-500/10 border-amber-500/30' },
  new_low: { label: '60日新低', cls: 'text-sky-400 bg-sky-500/10 border-sky-500/30' },
  volume_surge: { label: '放量', cls: 'text-violet-400 bg-violet-500/10 border-violet-500/30' },
}

const STATUS_META: Record<string, { label: string; cls: string }> = {
  triggered: { label: '触线', cls: 'border-rose-500/40 bg-rose-500/15 text-rose-400' },
  edge: { label: '临界', cls: 'border-amber-500/40 bg-amber-500/15 text-amber-400' },
  watch: { label: '观察', cls: 'border-slate-600/40 bg-slate-600/15 text-slate-400' },
}

const WINDOW_LABELS: Record<string, string> = { '3d': '3日', '10d': '10日', '30d': '30日' }

function Pct({ v, digits = 2 }: { v: number | null | undefined; digits?: number }) {
  if (v == null || Number.isNaN(v)) return <span className="font-mono text-[13px] text-slate-500">—</span>
  const pct = v * 100
  return (
    <span className={`font-mono text-[13px] ${pctTone(pct)}`}>
      {pct > 0 ? '+' : ''}{pct.toFixed(digits)}%
    </span>
  )
}

function SignalChip({ k }: { k: string }) {
  const meta = SIGNAL_META[k]
  if (!meta) return null
  return (
    <span className={`rounded border px-1.5 py-0.5 text-[10px] leading-none ${meta.cls}`}>
      {meta.label}
    </span>
  )
}

/** 贴近度条：|closeness| 相对 1（触线）的比例，≥100% 封顶红 */
function ClosenessBar({ c }: { c: number }) {
  const w = Math.min(100, Math.round(c * 100))
  const hot = c >= 1
  return (
    <div className="flex items-center gap-1.5">
      <div className="h-1 w-16 overflow-hidden rounded-full bg-slate-800">
        <div className={`h-full rounded-full ${hot ? 'bg-rose-500' : 'bg-amber-400'}`} style={{ width: `${w}%` }} />
      </div>
      <span className={`font-mono text-[10px] ${hot ? 'text-rose-400' : 'text-amber-400'}`}>
        {c.toFixed(2)}
      </span>
    </div>
  )
}

function IntradayCard({ row }: { row: IntradayRow }) {
  return (
    <li className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="flex items-center justify-between">
        <Link
          to={`/stock-detail?symbol=${encodeURIComponent(row.symbol)}`}
          className="min-w-0"
        >
          <p className="truncate text-sm font-medium text-slate-100">
            {row.symbol}
            {row.name ? <span className="ml-1.5 text-xs font-normal text-slate-400">{row.name}</span> : null}
          </p>
        </Link>
        <div className="text-right">
          <div className="font-mono text-sm text-slate-100">{fmtPrice(row.close)}</div>
          <Pct v={row.change_pct} />
        </div>
      </div>
      <div className="mt-2 flex flex-wrap items-center gap-1.5">
        {row.consecutive_limit_ups > 0 && (
          <span className="rounded border border-red-500/40 bg-red-500/15 px-1.5 py-0.5 text-[10px] text-red-400">
            {row.consecutive_limit_ups}连板
          </span>
        )}
        {row.signals.map(s => <SignalChip key={s} k={s} />)}
      </div>
      <div className="mt-2 grid grid-cols-3 gap-2 text-[11px] text-slate-500">
        <span>振幅 <span className="font-mono text-slate-300">{row.amplitude != null ? `${(row.amplitude * 100).toFixed(2)}%` : '—'}</span></span>
        <span>量比 <span className="font-mono text-slate-300">{row.vol_ratio_5d != null ? row.vol_ratio_5d.toFixed(2) : '—'}</span></span>
        <span>换手 <span className="font-mono text-slate-300">{row.turnover_rate != null ? `${(row.turnover_rate * 100).toFixed(2)}%` : '—'}</span></span>
      </div>
    </li>
  )
}

function DeviationCard({ row }: { row: AbnormalRow }) {
  const status = STATUS_META[row.status]
  return (
    <li className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="flex items-center justify-between">
        <Link
          to={`/stock-detail?symbol=${encodeURIComponent(row.symbol)}`}
          className="min-w-0"
        >
          <p className="truncate text-sm font-medium text-slate-100">
            {row.symbol}
            {row.st ? <span className="ml-1 text-[10px] text-amber-400">ST</span> : null}
            {row.name ? <span className="ml-1.5 text-xs font-normal text-slate-400">{row.name}</span> : null}
          </p>
        </Link>
        <div className="flex items-center gap-2 text-right">
          <div>
            <div className="font-mono text-sm text-slate-100">{fmtPrice(row.close)}</div>
            <Pct v={row.rt_pct} />
          </div>
          {status && (
            <span className={`shrink-0 rounded border px-1.5 py-0.5 text-[10px] leading-none ${status.cls}`}>
              {status.label}
            </span>
          )}
        </div>
      </div>
      <div className="mt-2 flex flex-wrap gap-x-4 gap-y-1.5">
        {Object.entries(row.windows).map(([w, stat]) => (
          <div key={w} className="flex items-center gap-1.5">
            <span className="w-7 text-[10px] text-slate-500">{WINDOW_LABELS[w] ?? w}</span>
            <span className={`font-mono text-[11px] ${pctTone(stat.value * 100)}`}>
              {(stat.value * 100).toFixed(1)}%
            </span>
            <span className="font-mono text-[10px] text-slate-600">
              /{(stat.threshold * 100).toFixed(0)}%
            </span>
            <ClosenessBar c={stat.closeness} />
          </div>
        ))}
      </div>
      {row.board && <p className="mt-1.5 text-[10px] text-slate-600">{row.board}规则</p>}
    </li>
  )
}

export default function AbnormalPage() {
  const [tab, setTab] = useState<Tab>('intraday')

  const intradayQ = useQuery({
    queryKey: ['abnormal-intraday'],
    queryFn: () => abnormalApi.intraday(100),
    enabled: tab === 'intraday',
    staleTime: 15_000,
  })
  const overviewQ = useQuery({
    queryKey: ['abnormal-overview'],
    queryFn: () => abnormalApi.overview(0.5, 100),
    enabled: tab === 'deviation',
    staleTime: 60_000,
  })

  const intradayRows = useMemo(() => intradayQ.data?.rows ?? [], [intradayQ.data])
  const devRows = useMemo(() => overviewQ.data?.rows ?? [], [overviewQ.data])
  const counts = overviewQ.data?.counts

  return (
    <PullToRefresh
      onRefresh={async () => {
        if (tab === 'intraday') await intradayQ.refetch()
        else await overviewQ.refetch()
      }}
    >
      <Segmented
        value={tab}
        onChange={v => setTab(v as Tab)}
        className="mb-3"
        options={[
          { value: 'intraday', label: '盘中异动' },
          { value: 'deviation', label: '偏移异动' },
        ]}
      />

      {tab === 'intraday' && (
        <div>
          {/* pending 期不印「— · 0 只」——那是把「还没加载」说成「当天没有异动」
              （零编造纪律的加载态面）；失败同理，错误块自会说明 */}
          <p className="mb-2 px-1 text-[11px] text-slate-500">
            {intradayQ.isPending || intradayQ.isError
              ? '单日强异动（涨停/炸板/新高/放量等信号）· 数据日加载中…'
              : `单日强异动（涨停/炸板/新高/放量等信号）· 数据日 ${intradayQ.data?.cache_date ?? '—'} · ${intradayRows.length} 只`}
          </p>
          {intradayQ.isPending && (
            <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>
          )}
          {intradayQ.isError && (
            <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
              {intradayQ.error?.message ?? '加载失败'}
            </p>
          )}
          {intradayRows.length === 0 && intradayQ.isSuccess && (
            <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
              本地无盘中异动数据 · 先在「数据同步」拉取
            </p>
          )}
          <ul className="space-y-2">
            {intradayRows.map(r => <IntradayCard key={r.symbol} row={r} />)}
          </ul>
        </div>
      )}

      {tab === 'deviation' && (
        <div>
          <p className="mb-2 px-1 text-[11px] text-slate-500">
            {overviewQ.isPending || overviewQ.isError
              ? '多日累计涨跌贴近交易所异动线 · 数据日加载中…'
              : `多日累计涨跌贴近交易所异动线 · 数据日 ${overviewQ.data?.cache_date ?? '—'}`
                + (counts ? ` · 触线 ${counts.triggered} / 临界 ${counts.edge} / 观察 ${counts.watch}` : '')}
          </p>
          {overviewQ.isPending && (
            <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>
          )}
          {overviewQ.isError && (
            <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
              {overviewQ.error?.message ?? '加载失败'}
            </p>
          )}
          {devRows.length === 0 && overviewQ.isSuccess && (
            <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
              无贴近异动线的标的（min_closeness 0.5）· 先在「数据同步」拉取
            </p>
          )}
          <ul className="space-y-2">
            {devRows.map(r => <DeviationCard key={r.symbol} row={r} />)}
          </ul>
        </div>
      )}
    </PullToRefresh>
  )
}
