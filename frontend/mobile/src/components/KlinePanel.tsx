import { useEffect, useMemo, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { SpinLoading } from 'antd-mobile'
import { ColorType, createChart } from 'lightweight-charts'
import type {
  CandlestickData,
  IChartApi,
  ISeriesApi,
  SeriesMarker,
  Time,
  UTCTimestamp,
} from 'lightweight-charts'
import { klineApi } from '../api/watch'
import type { MinuteKlineSession } from '../api/watch'
import { LIMIT_MARKER_LEGEND, buildLimitMarkers } from '../lib/limitMarkers'

// K 线面板（stock-detail-groups 票从 WatchPage 抽出共享）：日 K + 60m/15m
// 会话对齐重采样，lightweight-charts 蜡烛图（A 股语义红涨绿跌）。
// 周期：日线 time=业务日字符串；日内 time=伪 UTC 秒（标签即上海墙钟）。
//
// M55：日 K 叠加涨跌停标注（板/炸/跌/翘），数据面直接用 M53 后端列的
// 四信号 + 连板数 + 判定价（纯函数见 lib/limitMarkers.ts，口径与桌面 vendor
// StockDailyKChart 同源）。分钟周期无该数据面 → 标注只对日 K 生效。

type Period = '1d' | '60m' | '15m'

const PERIODS: { key: Period; label: string }[] = [
  { key: '1d', label: '日K' },
  { key: '60m', label: '60分' },
  { key: '15m', label: '15分' },
]

export function KlinePanel({ symbol }: { symbol: string }) {
  const [period, setPeriod] = useState<Period>('1d')
  // 涨跌停标注开关（默认开：涨停/炸板/跌停/翘板是 A 股看盘第一眼信息）
  const [showLimitMarks, setShowLimitMarks] = useState(true)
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

  // 涨跌停标注（M55）：纯函数对外只出 date/text/position/color，这里补
  // lightweight-charts 的 time/shape/size；日线无 K 行（ETF/index 无该面）
  // 时结果为空 → 图上自然无标注。
  const limitMarkers = useMemo<SeriesMarker<Time>[]>(() => {
    if (!showLimitMarks) return []
    return buildLimitMarkers(dailyQ.data?.rows ?? []).map(m => ({
      time: m.date as Time,
      position: m.position,
      color: m.color,
      shape: m.event === 'limit_up' ? 'arrowUp' : m.event === 'limit_down' ? 'arrowDown' : 'circle',
      text: m.text,
    }))
  }, [showLimitMarks, dailyQ.data])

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

  // M55：标注随数据/开关更新（setData 之后再 setMarkers，避免被整表替换清掉）
  useEffect(() => {
    seriesRef.current?.setMarkers(limitMarkers)
  }, [limitMarkers])

  return (
    <div>
      <div className="mb-2 flex items-center gap-1.5">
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
        {period === '1d' && (
          <button
            type="button"
            aria-pressed={showLimitMarks}
            onClick={() => setShowLimitMarks(v => !v)}
            className={`ml-auto rounded-full px-2.5 py-1 text-[11px] transition-colors ${
              showLimitMarks
                ? 'bg-amber-500/15 text-amber-300'
                : 'border border-slate-800 text-slate-500 active:bg-slate-800'
            }`}
          >
            涨跌停标
          </button>
        )}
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
      {period === '1d' && showLimitMarks && limitMarkers.length > 0 && (
        <div className="mt-1.5 flex flex-wrap items-center justify-center gap-x-2.5 gap-y-1 text-[10px] text-slate-600">
          {LIMIT_MARKER_LEGEND.map(item => (
            <span key={item.label} className="inline-flex items-center gap-1" title={item.hint}>
              <span
                className="inline-block h-1.5 w-1.5 rounded-full"
                style={{ backgroundColor: item.color }}
              />
              {item.label}·{item.hint}
            </span>
          ))}
        </div>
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
