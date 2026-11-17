import { useMemo, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { Play, Search, Sparkles } from 'lucide-react'
import { PullToRefresh, SpinLoading, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import { screenerApi } from '../api/screener'
import type { ScreenerPreset, ScreenerResult, ScreenerRow } from '../api/screener'
import { fmtPrice, pctTone } from '../lib/format'

// 选股页（mobile-screener 票）：桌面选股页核心能力的移动形态。
//  - GET /api/screener/strategies → 25 个预设策略列表（内置/自定义、标签、
//    适用资产）；
//  - POST /api/screener/run_preset → 用默认参数跑策略，结果表展示核心指标。
// 不做的部分：conditions 自定义构建器（重表单，留桌面）——同因子/信号取舍。
// 口径：change_pct/vol_ratio_5d 等为比例/倍数；name 可能 null（后端缺源如
// 实 null），此时显示代码不造假名（ADR-0003）。

const ASSET_LABEL: Record<string, string> = { stock: '股票', etf: 'ETF' }

function ResultRow({ row }: { row: ScreenerRow }) {
  const pct = row.change_pct != null ? row.change_pct * 100 : null
  const name = row.name ?? row.symbol.slice(0, 6)
  return (
    <li className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="flex items-center justify-between">
        <Link to={`/stock-detail?symbol=${encodeURIComponent(row.symbol)}`} className="min-w-0">
          <p className="truncate text-sm font-medium text-slate-100">
            {name}
            {row.name == null && <span className="ml-1 text-[10px] text-slate-600">(代码)</span>}
          </p>
          <p className="mt-0.5 font-mono text-[10px] text-slate-600">{row.symbol}</p>
        </Link>
        <div className="text-right">
          <p className="font-mono text-sm text-slate-100">{fmtPrice(row.close)}</p>
          <p className={`font-mono text-xs ${pctTone(pct)}`}>
            {pct != null ? `${pct > 0 ? '+' : ''}${pct.toFixed(2)}%` : '—'}
          </p>
        </div>
      </div>
      <div className="mt-2 flex flex-wrap gap-x-3 gap-y-1 text-[10px] text-slate-500">
        {row.vol_ratio_5d != null && <span>量比 <span className="font-mono text-slate-300">{row.vol_ratio_5d.toFixed(2)}</span></span>}
        {row.turnover_rate != null && <span>换手 <span className="font-mono text-slate-300">{(row.turnover_rate * 100).toFixed(2)}%</span></span>}
        {row.rsi_14 != null && <span>RSI14 <span className="font-mono text-slate-300">{row.rsi_14.toFixed(1)}</span></span>}
        {row.consecutive_limit_ups > 0 && <span className="text-red-400">{row.consecutive_limit_ups}连板</span>}
      </div>
    </li>
  )
}

export default function ScreenerPage() {
  const presetsQ = useQuery({ queryKey: ['screener-presets'], queryFn: screenerApi.strategies, staleTime: 600_000 })
  const [q, setQ] = useState('')
  const [asset, setAsset] = useState<string>('all')
  const [running, setRunning] = useState<string | null>(null)
  const [result, setResult] = useState<ScreenerResult | null>(null)
  const [err, setErr] = useState<string | null>(null)

  const presets = presetsQ.data?.presets ?? []
  const visible = useMemo(() => {
    const kw = q.trim().toLowerCase()
    return presets.filter(p => {
      if (asset !== 'all' && !p.asset_types.includes(asset)) return false
      if (kw && !`${p.id} ${p.name} ${p.description} ${p.tags.join(' ')}`.toLowerCase().includes(kw)) return false
      return true
    })
  }, [presets, q, asset])

  const run = async (p: ScreenerPreset) => {
    if (running) return
    setRunning(p.id)
    setErr(null)
    setResult(null)
    try {
      const at = p.asset_types.includes('stock') ? 'stock' : p.asset_types[0]
      const r = await screenerApi.runPreset(p.id, at)
      setResult(r)
      if (r.rows.length === 0) Toast.show({ content: '本次无标的命中' })
    } catch (e) {
      const msg = e instanceof ApiError ? e.message : '运行失败，请稍后重试'
      setErr(msg)
      Toast.show({ content: msg, position: 'top' })
    } finally {
      setRunning(null)
    }
  }

  return (
    <PullToRefresh onRefresh={async () => { await presetsQ.refetch() }}>
      <div className="mb-3 flex items-center gap-2 rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2">
        <Search size={14} className="shrink-0 text-slate-500" />
        <input
          value={q}
          onChange={e => setQ(e.target.value)}
          placeholder="搜索策略名称 / 标签"
          className="min-w-0 flex-1 bg-transparent text-sm text-slate-100 outline-none placeholder:text-slate-600"
        />
      </div>

      <div className="mb-3 flex gap-1.5">
        {[['all', '全部'], ['stock', '股票'], ['etf', 'ETF']].map(([v, label]) => (
          <button
            key={v}
            type="button"
            onClick={() => setAsset(v)}
            className={`flex-1 rounded-lg border py-1.5 text-[11px] ${
              asset === v
                ? 'border-sky-500/50 bg-sky-500/20 text-sky-300'
                : 'border-slate-700 bg-slate-900/60 text-slate-400'
            }`}
          >
            {label}
          </button>
        ))}
      </div>

      {result && (
        <section className="mb-4 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
          <div className="flex items-center justify-between">
            <div>
              <p className="flex items-center gap-1 text-sm font-medium text-emerald-400">
                <Sparkles size={13} /> {result.strategy}
              </p>
              <p className="mt-1 text-[11px] text-slate-500">
                数据日 {result.as_of ?? '—'} · 命中 {result.total} 只 · 后端 {result.elapsed_ms}ms
              </p>
            </div>
            <button
              type="button"
              onClick={() => setResult(null)}
              className="rounded border border-slate-700 px-2 py-1 text-[10px] text-slate-500"
            >
              收起
            </button>
          </div>
          {result.rows.length > 0 && (
            <ul className="mt-3 space-y-1.5">
              {result.rows.slice(0, 50).map(r => <ResultRow key={r.symbol} row={r} />)}
            </ul>
          )}
          {result.rows.length > 50 && (
            <p className="mt-2 text-center text-[10px] text-slate-600">仅显示前 50 只（共 {result.total} 只）</p>
          )}
        </section>
      )}

      <p className="mb-2 px-1 text-[11px] text-slate-500">预设策略 {visible.length} 个 · 点「运行」按默认参数选股</p>
      {presetsQ.isPending && <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>}
      {presetsQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {presetsQ.error?.message ?? '加载失败'}
        </p>
      )}
      {presetsQ.isSuccess && visible.length === 0 && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          无匹配策略 · 换个关键词或资产类型
        </p>
      )}
      {err && <p className="mb-2 rounded-lg border border-rose-500/30 bg-rose-500/10 px-3 py-2 text-[11px] text-rose-400">{err}</p>}

      <ul className="space-y-2">
        {visible.map(p => (
          <li key={p.id} className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
            <div className="flex items-start justify-between gap-2">
              <div className="min-w-0">
                <p className="truncate text-sm font-medium text-slate-100">{p.name}</p>
                <p className="mt-0.5 line-clamp-2 text-[11px] leading-relaxed text-slate-500">{p.description}</p>
                <div className="mt-1.5 flex flex-wrap gap-1">
                  {p.asset_types.map(a => (
                    <span key={a} className="rounded border border-slate-700 px-1.5 py-0.5 text-[9px] text-slate-500">
                      {ASSET_LABEL[a] ?? a}
                    </span>
                  ))}
                  {p.tags.slice(0, 3).map(t => (
                    <span key={t} className="rounded border border-sky-500/30 bg-sky-500/10 px-1.5 py-0.5 text-[9px] text-sky-400">
                      {t}
                    </span>
                  ))}
                </div>
              </div>
              <button
                type="button"
                disabled={running != null}
                onClick={() => void run(p)}
                className="flex shrink-0 items-center gap-1 rounded-lg border border-emerald-500/40 bg-emerald-500/15 px-2.5 py-1.5 text-[11px] text-emerald-300 active:bg-emerald-500/25 disabled:opacity-50"
              >
                {running === p.id ? <SpinLoading color="primary" style={{ width: 12, height: 12 }} /> : <Play size={11} />}
                {running === p.id ? '运行中' : '运行'}
              </button>
            </div>
          </li>
        ))}
      </ul>

      <p className="mt-3 px-1 text-[10px] leading-relaxed text-slate-600">
        按预设默认参数选股（全市场）。自定义条件与参数调节请用桌面端。结果 name 缺失时如实显示代码。
      </p>
    </PullToRefresh>
  )
}
