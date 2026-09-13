import { useEffect, useMemo, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { ArrowLeft } from 'lucide-react'
import { SpinLoading } from 'antd-mobile'
import { ColorType, createChart } from 'lightweight-charts'
import type { CandlestickData, IChartApi, ISeriesApi, Time, UTCTimestamp } from 'lightweight-charts'
import { QUOTE_REFRESH_MS, klineApi, quotePct, watchApi, watchQK } from '../api/watch'
import type { MinuteKlineSession } from '../api/watch'
import { fmtPct, fmtPrice, pctTone } from '../lib/format'

// 看盘页（/，tab1，票 M9-02）：
//  - 关注标的快照卡：GET /api/watchlist（列表序）∪ GET /api/watchlist/quotes（15s 轮询）。
//    票面提的 /api/data/quotes 后端不存在（DataTspController 仅 /api/data/status），
//    行情快照唯一轮询端点即 /api/watchlist/quotes（WatchlistQuoteQryExe，缓存命中子集、
//    缺字段 null 不补零）——卡片如实渲染「—」。
//  - 点卡片进入 K 线子视图（页内 state，路由不改 App.tsx）：lightweight-charts 蜡烛图，
//    周期 日 / 60分 / 15分——后端仅原生日线与 1 分钟分时（minute-range），无 15m/60m
//    聚合端点，故 60m/15m 由前端按 A 股时段（09:30–11:30 / 13:00–15:00）会话对齐重采样。
//  - 红涨绿跌（bull/bear，A 股语义），色值与 lib/format.ts 口径一致。

type Period = '1d' | '60m' | '15m'

const PERIODS: { key: Period; label: string }[] = [
  { key: '1d', label: '日K' },
  { key: '60m', label: '60分' },
  { key: '15m', label: '15分' },
]

export default function WatchPage() {
  const [active, setActive] = useState<string | null>(null)
  if (active == null) {
    return <QuoteCards onOpen={setActive} />
  }
  return <KlinePanel symbol={active} onBack={() => setActive(null)} />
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
      <div className="flex justify-end">
        <Link to="/watchlist" className="text-[11px] text-sky-400 underline-offset-2">
          分组管理 →
        </Link>
      </div>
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

// ------------------------------------------------------------ K 线子视图

function KlinePanel({ symbol, onBack }: { symbol: string; onBack: () => void }) {
  const [period, setPeriod] = useState<Period>('1d')
  const dailyQ = useQuery({
    queryKey: ['kline', 'daily', symbol],
    queryFn: () => klineApi.daily(symbol, 120),
    enabled: period === '1d',
  })
  const rangeQ = useQuery({
    queryKey: ['kline', 'minute-range', symbol],
    queryFn: () => klineApi.minuteRange(symbol, 10),
    enabled: period !== '1d',
  })
  const namesQ = useQuery({
    queryKey: ['instruments', 'names', symbol],
    queryFn: () => klineApi.names([symbol]),
  })
  const name = namesQ.data?.names?.[symbol] ?? null

  const candles = useMemo<CandlestickData<Time>[]>(() => {
    if (period === '1d') {
      // 日线 time 用业务日字符串 "YYYY-MM-DD"
      return (dailyQ.data?.rows ?? []).map(r => ({
        time: r.date as Time,
        open: r.open,
        high: r.high,
        low: r.low,
        close: r.close,
      }))
    }
    return aggregateMinuteCandles(rangeQ.data?.sessions ?? [], period === '60m' ? 60 : 15)
  }, [period, dailyQ.data, rangeQ.data])

  const activeQ = period === '1d' ? dailyQ : rangeQ
  const err = activeQ.isError ? (activeQ.error?.message ?? 'K 线加载失败') : null
  const loading = activeQ.isPending && err == null

  const containerRef = useRef<HTMLDivElement | null>(null)
  const chartRef = useRef<IChartApi | null>(null)
  const seriesRef = useRef<ISeriesApi<'Candlestick'> | null>(null)

  // 图表生命周期：建一次；StrictMode 双挂载由 cleanup chart.remove() 兜底
  useEffect(() => {
    const el = containerRef.current
    if (el == null) return
    const chart = createChart(el, {
      width: el.clientWidth,
      height: el.clientHeight,
      layout: {
        background: { type: ColorType.Solid, color: 'transparent' },
        textColor: '#94a3b8',
        fontSize: 11,
      },
      grid: {
        vertLines: { color: 'rgba(148,163,184,0.08)' },
        horzLines: { color: 'rgba(148,163,184,0.08)' },
      },
      timeScale: { timeVisible: false, secondsVisible: false, borderVisible: false },
      rightPriceScale: { borderVisible: false },
    })
    const series = chart.addCandlestickSeries({
      // A 股语义：红涨绿跌
      upColor: '#ef4444',
      downColor: '#22c55e',
      borderUpColor: '#ef4444',
      borderDownColor: '#22c55e',
      wickUpColor: '#ef4444',
      wickDownColor: '#22c55e',
    })
    chartRef.current = chart
    seriesRef.current = series
    const ro = new ResizeObserver(() => {
      chart.applyOptions({ width: el.clientWidth })
    })
    ro.observe(el)
    return () => {
      ro.disconnect()
      chart.remove()
      chartRef.current = null
      seriesRef.current = null
    }
  }, [])

  // 周期切换：日内周期打开时间轴（伪 UTC 秒 → 标签即上海墙钟）
  useEffect(() => {
    chartRef.current?.applyOptions({ timeScale: { timeVisible: period !== '1d' } })
  }, [period])

  useEffect(() => {
    const series = seriesRef.current
    const chart = chartRef.current
    if (series == null || chart == null || candles.length === 0) return
    series.setData(candles)
    chart.timeScale().fitContent()
  }, [candles])

  return (
    <div>
      <div className="mb-3 flex items-center gap-2.5">
        <button
          type="button"
          onClick={onBack}
          aria-label="返回看盘"
          className="rounded-lg border border-slate-800 p-1.5 text-slate-300 active:bg-slate-800"
        >
          <ArrowLeft size={18} />
        </button>
        <div className="min-w-0">
          <div className="truncate text-sm font-medium text-slate-100">{name ?? '—'}</div>
          <div className="font-mono text-xs text-slate-500">{symbol}</div>
        </div>
        <Link
          to={`/stock-detail?symbol=${encodeURIComponent(symbol)}`}
          className="ml-auto shrink-0 rounded-lg border border-slate-800 px-2 py-1.5 text-[10px] text-sky-400"
        >
          详情
        </Link>
      </div>

      <div className="mb-2 flex gap-1.5">
        {PERIODS.map(p => (
          <button
            key={p.key}
            type="button"
            onClick={() => setPeriod(p.key)}
            className={`rounded-full px-3 py-1 text-xs transition-colors ${
              p.key === period
                ? 'bg-sky-500/15 text-sky-300'
                : 'border border-slate-800 text-slate-400 active:bg-slate-800'
            }`}
          >
            {p.label}
          </button>
        ))}
      </div>

      <div className="relative h-[280px] overflow-hidden rounded-xl border border-slate-800 bg-slate-900/60">
        <div ref={containerRef} className="h-full w-full" />
        {(loading || err != null || candles.length === 0) && (
          <div className="absolute inset-0 flex items-center justify-center bg-slate-950/70 text-sm">
            {loading ? (
              <SpinLoading color="primary" />
            ) : err != null ? (
              <span className="px-6 text-center text-red-400">{err}</span>
            ) : (
              <span className="px-6 text-center text-slate-500">暂无 K 线数据</span>
            )}
          </div>
        )}
      </div>

      {period !== '1d' && (
        <p className="mt-2 text-center text-[11px] text-slate-600">
          最近 10 个分时交易日 · 1 分钟线按 {period === '60m' ? 60 : 15} 分钟重采样
        </p>
      )}
    </div>
  )
}

// ------------------------------------------------------------ 分钟重采样

/**
 * 1 分钟会话 → N 分钟蜡烛（会话对齐分桶）。
 * 分钟轴：上午 09:30–11:30、下午 13:00–15:00 顺序铺平（各 120 根，偏移 1..240，
 * bar 按结束时刻命名——09:31 首根 / 11:30、15:00 收官，09:30/13:00 兜底归并）。
 * 桶内 OHLC = 首开/最高/最低/收；分钟 open 缺源 null 以当根 close 代理（同源实测值，
 * 不臆造）。time 为「上海墙钟当 UTC」的伪秒值——lightweight-charts 以 UTC 渲染，
 * 标签即墙钟时刻（无时区依赖）。
 */
function aggregateMinuteCandles(
  sessions: MinuteKlineSession[],
  minutes: number,
): CandlestickData<Time>[] {
  const out: CandlestickData<Time>[] = []
  for (const s of sessions) {
    let idx = -1
    let cur: { open: number; high: number; low: number; close: number } | null = null
    const flush = () => {
      if (cur != null) {
        const endOffset = (idx + 1) * minutes
        out.push({ time: offsetToTime(s.date, endOffset) as UTCTimestamp, ...cur })
      }
      cur = null
    }
    for (const r of s.rows) {
      const off = tradingMinuteOffset(r.datetime)
      if (off < 0) continue
      const b = Math.floor((off - 1) / minutes)
      if (b !== idx) {
        flush()
        idx = b
        const open = r.open ?? r.close
        cur = {
          open,
          high: Math.max(open, r.high),
          low: Math.min(open, r.low),
          close: r.close,
        }
      } else if (cur != null) {
        cur.high = Math.max(cur.high, r.high)
        cur.low = Math.min(cur.low, r.low)
        cur.close = r.close
      }
    }
    flush()
  }
  return out
}

/** "yyyy-MM-dd HH:mm" → 交易分钟偏移（1..240）；盘外返回 -1 */
function tradingMinuteOffset(datetime: string): number {
  const hh = Number(datetime.slice(11, 13))
  const mm = Number(datetime.slice(14, 16))
  const m = hh * 60 + mm
  if (m >= 570 && m <= 690) return Math.max(1, m - 570) // 上午 09:30–11:30
  if (m >= 780 && m <= 900) return Math.max(121, m - 660) // 下午 13:00–15:00
  return -1
}

/** 偏移（1..240）→ 桶结束时刻的伪 UTC 秒（墙钟 = 上海时间） */
function offsetToTime(date: string, offset: number): number {
  const m = offset <= 120 ? 570 + offset : 660 + offset
  const hh = String(Math.floor(m / 60)).padStart(2, '0')
  const mm = String(m % 60).padStart(2, '0')
  return Date.parse(`${date}T${hh}:${mm}:00Z`) / 1000
}
