import { useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link, useSearchParams } from 'react-router-dom'
import { DatePicker, PullToRefresh, Segmented, SpinLoading, TextArea } from 'antd-mobile'
import { recapApi, recapAnalyzeStream } from '../api/recap'
import type { DragonStockItem, HotMoneyGroup } from '../api/recap'
import type { RecapAnalyzeEvent } from '../lib/recapStream'
import { pctTone } from '../lib/format'
import Markdown from '../components/Markdown'

// 复盘数据页（mobile-recap 票）：桌面 custom/review 的龙虎榜 + 竞价对标
// 数据面移动形态。M61 补第三页签「AI 复盘」：POST /api/market-recap/analyze
// NDJSON 流（meta/delta/error/done 事件族，AiAnalyzeEvents 同源）——原注释
// 「端点未移植」系陈旧断言（AiAnalyzeTspController 早已在役），一并纠偏。
//  - 龙虎榜：全榜 / 机构 / 游资 三段——股票行（涨跌/净买额亿/净买占比/
//    买卖额），游资按席位分组（席位名 + 当日总买入 → 席位上榜股）。
//  - 竞价对标：竞价涨幅% 大字 + 概念 tags + 当日走势（开盘占比/涨幅/
//    次日 d1 如实「—」）。
// 单位口径（api/recap.ts 注释）：龙虎榜 change/net_rate 为比例 ×100，
// auction_pct 为百分数原样，金额元 → 亿元（/1e8）。缺料如实不补零。

type Tab = 'dragon' | 'auction' | 'ai'
type DragonSeg = 'all' | 'org' | 'hot'

/**
 * M61「AI 复盘」页签：POST /api/market-recap/analyze 流式消费。
 * as_of 沿用页面日期步进/日历（null = 最新交易日，后端回退语义兜底）；
 * focus 可选关注点透传。事件族 meta（as_of/emotion/summary）→ 信息行、
 * delta → markdown 累积渲染、error → 红字如实（未配 AI/无数据均后端
 * fail-closed 文案）、done → 收尾；ping 静默。生成中可中断（Abort）。
 */
function AiRecapSection({ asOf }: { asOf?: string }) {
  const [focus, setFocus] = useState('')
  const [streaming, setStreaming] = useState(false)
  const [meta, setMeta] = useState<{ as_of?: string; emotion_label?: string; emotion_score?: number; summary?: string } | null>(null)
  const [content, setContent] = useState('')
  const [err, setErr] = useState<string | null>(null)
  const abortRef = useRef<AbortController | null>(null)

  const run = async () => {
    const ctrl = new AbortController()
    abortRef.current = ctrl
    setStreaming(true)
    setErr(null)
    setMeta(null)
    setContent('')
    try {
      for await (const ev of recapAnalyzeStream(
        { as_of: asOf, focus: focus.trim() || undefined },
        ctrl.signal,
      )) {
        const e: RecapAnalyzeEvent = ev
        if (e.type === 'meta') {
          setMeta({
            as_of: e.as_of ?? undefined,
            emotion_label: e.emotion_label ?? undefined,
            emotion_score: e.emotion_score ?? undefined,
            summary: e.summary,
          })
        } else if (e.type === 'delta') {
          setContent(prev => prev + e.content)
        } else if (e.type === 'error') {
          setErr(e.message)
          break
        } else if (e.type === 'done') {
          break
        }
      }
    } catch (e2) {
      // 中断 = 用户主动停止，非错误
      if (!(e2 instanceof DOMException && e2.name === 'AbortError')) {
        setErr(e2 instanceof Error ? e2.message : '生成失败')
      }
    } finally {
      setStreaming(false)
      abortRef.current = null
    }
  }

  return (
    <div className="space-y-2">
      <TextArea
        placeholder="可选：关注点（如 缩量回踩后的方向选择）"
        value={focus}
        onChange={setFocus}
        maxLength={200}
        rows={1}
        autoSize={{ minRows: 1, maxRows: 3 }}
        disabled={streaming}
        className="rounded-xl border border-slate-800 bg-slate-900/60 text-xs"
      />
      <button
        type="button"
        onClick={() => (streaming ? abortRef.current?.abort() : void run())}
        disabled={!streaming && content.length > 0 && err == null ? false : false}
        className={`w-full rounded-xl border py-2 text-xs transition-colors ${
          streaming
            ? 'border-slate-700 text-slate-400 active:bg-slate-800'
            : 'border-sky-500/40 bg-sky-500/10 text-sky-300 active:bg-sky-500/20'
        }`}
      >
        {streaming ? '停止生成' : content ? '重新生成' : '生成 AI 复盘'}
      </button>
      {meta && (
        <p className="px-1 text-[10px] text-slate-500">
          {meta.as_of ? `数据日 ${meta.as_of}` : ''}
          {meta.emotion_label ? ` · 情绪 ${meta.emotion_label}` : ''}
          {meta.emotion_score != null ? ` (${meta.emotion_score.toFixed(0)}分)` : ''}
        </p>
      )}
      {err && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {err}
        </p>
      )}
      {content && (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2">
          <Markdown>{content}</Markdown>
        </div>
      )}
      {streaming && !content && (
        <div className="grid place-items-center py-10"><SpinLoading color="primary" /></div>
      )}
    </div>
  )
}

/** 元 → 亿元字符串（2 位小数）；带符号由数值本身携带 */
function fmtYi(v: number): string {
  return `${(v / 1e8).toFixed(2)}亿`
}

function StockRow({ item, showRanks = false }: { item: DragonStockItem; showRanks?: boolean }) {
  const pct = item.change * 100
  // 转债/B股等无 thscode（后端缺源如实 null，ADR-0003）：显示 ticker、
  // 无详情链接（无 symbol 可跳）、无 rank 徽章——不造代码不硬跳
  const codeLabel = item.thscode != null ? item.thscode.slice(0, 6) : (item.ticker ?? '')
  const name = item.name ?? codeLabel
  // M17-P3 连板状态徽标（口径见后端 ladder_note：首板/N连板/昨日首板/昨N连板）
  const codeBlock = (
    <p className="truncate text-[13px] font-medium text-slate-100">
      {showRanks && item.hot_rank != null && (
        <span className="mr-1 font-mono text-[10px] text-slate-500">#{item.hot_rank}</span>
      )}
      {name}
      {item.ladder_note && (
        <span className="ml-1 rounded bg-red-500/15 px-1 py-px text-[10px] text-red-400">
          {item.ladder_note}
        </span>
      )}
      {codeLabel && <span className="ml-1 font-mono text-[10px] text-slate-500">{codeLabel}</span>}
    </p>
  )
  return (
    <div className="py-1.5">
      <div className="flex items-center justify-between">
        {item.thscode != null ? (
          <Link to={`/stock-detail?symbol=${encodeURIComponent(item.thscode)}`} className="min-w-0">
            {codeBlock}
          </Link>
        ) : (
          <div className="min-w-0">{codeBlock}</div>
        )}
        <div className="flex shrink-0 items-baseline gap-3 text-right">
          <span className={`font-mono text-[12px] ${pctTone(pct)}`}>{pct.toFixed(2)}%</span>
          <span className={`w-20 font-mono text-[13px] ${item.net_value >= 0 ? 'text-red-400' : 'text-emerald-400'}`}>
            {fmtYi(item.net_value)}
          </span>
        </div>
      </div>
      {item.concept_list != null && item.concept_list.length > 0 && (
        <div className="mt-1 flex flex-wrap gap-1">
          {item.concept_list.slice(0, 2).map(t => (
            <span key={t} className="rounded border border-slate-700 px-1.5 py-px text-[10px] text-slate-500">
              {t}
            </span>
          ))}
        </div>
      )}
    </div>
  )
}

function HotMoneyCard({ group }: { group: HotMoneyGroup }) {
  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <div className="mb-1.5 flex items-center justify-between">
        <p className="text-sm font-medium text-violet-300">{group.name}</p>
        <p className="font-mono text-xs text-red-400">买 {fmtYi(group.buying)}</p>
      </div>
      <div className="divide-y divide-slate-800/70">
        {group.rows.map((r, i) => <StockRow key={`${r.thscode ?? r.ticker}-${i}`} item={r} />)}
      </div>
    </div>
  )
}

export default function RecapPage() {
  // ?tab= 直达（首页磁贴「龙虎榜」入口；缺省 dragon）
  const [params] = useSearchParams()
  const [tab, setTab] = useState<Tab>(params.get('tab') === 'auction' ? 'auction' : 'dragon')
  const [seg, setSeg] = useState<DragonSeg>('all')

  // [M21-P1] 日期切换：queryDate=null = 最新交易日；步进/日历以后端响应的
  // trade_date 为基准（非交易日/未来日后端回退 fallback_prev 如实标注）
  const [queryDate, setQueryDate] = useState<string | null>(null)
  const [dateVisible, setDateVisible] = useState(false)

  const dragonQ = useQuery({
    queryKey: ['recap-dragon', queryDate],
    queryFn: () => recapApi.dragonTiger(queryDate ?? undefined),
    enabled: tab === 'dragon',
    staleTime: 5 * 60_000,
  })
  const auctionQ = useQuery({
    queryKey: ['recap-auction', queryDate],
    queryFn: () => recapApi.auctionBenchmark(queryDate ?? undefined),
    enabled: tab === 'auction',
    staleTime: 5 * 60_000,
  })

  const loading = tab === 'dragon' ? dragonQ.isPending : auctionQ.isPending
  const error = tab === 'dragon' ? dragonQ.error : auctionQ.error
  const tradeDate = (tab === 'dragon' ? dragonQ.data?.trade_date : auctionQ.data?.trade_date) ?? '—'

  /** 本地日历日 ±N（仅步进入参；交易日归属由后端回退语义兜底）。 */
  const stepDate = (base: string, days: number): string => {
    const dt = new Date(base + 'T00:00:00')
    dt.setDate(dt.getDate() + days)
    const y = dt.getFullYear()
    const m = String(dt.getMonth() + 1).padStart(2, '0')
    const d = String(dt.getDate()).padStart(2, '0')
    return `${y}-${m}-${d}`
  }

  return (
    <PullToRefresh
      onRefresh={async () => {
        if (tab === 'dragon') await dragonQ.refetch()
        else await auctionQ.refetch()
      }}
    >
      <Segmented
        value={tab}
        onChange={v => setTab(v as Tab)}
        className="mb-3"
        options={[
          { value: 'dragon', label: '龙虎榜' },
          { value: 'auction', label: '竞价对标' },
          { value: 'ai', label: 'AI 复盘' },
        ]}
      />

      <div className="mb-2 flex items-center justify-between px-1 text-[11px] text-slate-500">
        <button
          type="button"
          className="rounded border border-slate-700 px-2 py-1 text-slate-400 disabled:opacity-40"
          disabled={tradeDate === '—'}
          onClick={() => setQueryDate(stepDate(tradeDate, -1))}
        >
          ‹ 前一日
        </button>
        <span className="flex items-center gap-1.5">
          <button
            type="button"
            className="text-slate-400 underline-offset-2"
            onClick={() => setDateVisible(true)}
          >
            交易日 {tradeDate}
          </button>
          {queryDate && tradeDate !== '—' && (
            <button
              type="button"
              className="rounded border border-sky-500/40 px-1.5 py-0.5 text-[10px] text-sky-400"
              onClick={() => setQueryDate(null)}
            >
              回最新
            </button>
          )}
        </span>
        <button
          type="button"
          className="rounded border border-slate-700 px-2 py-1 text-slate-400 disabled:opacity-40"
          disabled={tradeDate === '—'}
          onClick={() => setQueryDate(stepDate(tradeDate, 1))}
        >
          后一日 ›
        </button>
      </div>
      <DatePicker
        title="选择交易日"
        visible={dateVisible}
        onClose={() => setDateVisible(false)}
        max={new Date()}
        onConfirm={v => {
          setDateVisible(false)
          const y = v.getFullYear()
          const m = String(v.getMonth() + 1).padStart(2, '0')
          const d = String(v.getDate()).padStart(2, '0')
          setQueryDate(`${y}-${m}-${d}`)
        }}
      />

      <p className="mb-2 px-1 text-[11px] text-slate-500">
        {tab === 'dragon' && dragonQ.data
          ? `全榜 ${dragonQ.data.all.stock_count} 股 / 机构 ${dragonQ.data.org.stock_count} / 游资 ${dragonQ.data.hot_money.count} 条`
          : ''}
        {tab === 'auction' && auctionQ.data ? `${auctionQ.data.count} 只` : ''}
        {dragonQ.data?.state === 'fallback_prev' || auctionQ.data?.state === 'fallback_prev'
          ? ' · 所选日无数据，已回退上一交易日'
          : ''}
      </p>

      {loading && <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>}
      {error && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {error.message ?? '加载失败'}
        </p>
      )}

      {tab === 'dragon' && dragonQ.data && (
        <div>
          <Segmented
            value={seg}
            onChange={v => setSeg(v as DragonSeg)}
            className="mb-3"
            options={[
              { value: 'all', label: '全榜' },
              { value: 'org', label: '机构' },
              { value: 'hot', label: '游资' },
            ]}
          />
          {seg === 'all' && (
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-1">
              <div className="divide-y divide-slate-800/70">
                {dragonQ.data.all.stock_items.map((r, i) => <StockRow key={`${r.thscode ?? r.ticker}-${i}`} item={r} showRanks />)}
              </div>
            </div>
          )}
          {seg === 'org' && (
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-1">
              <div className="divide-y divide-slate-800/70">
                {dragonQ.data.org.stock_items.map((r, i) => <StockRow key={`${r.thscode ?? r.ticker}-${i}`} item={r} />)}
              </div>
            </div>
          )}
          {seg === 'hot' && (
            <div className="space-y-2">
              {dragonQ.data.hot_money.hot_money_items.map(g => <HotMoneyCard key={g.name} group={g} />)}
            </div>
          )}
          {seg !== 'hot' && (
            <p className="mt-1.5 px-1 text-[10px] text-slate-600">
              净买额 = 买入 − 卖出（红色净买 / 绿色净卖）· 点名称进详情
            </p>
          )}
        </div>
      )}

      {tab === 'ai' && <AiRecapSection asOf={queryDate ?? undefined} />}

      {tab === 'auction' && auctionQ.data && (
        <ul className="space-y-2">
          {auctionQ.data.items.map(it => (
            <li key={it.thscode} className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <div className="flex items-center justify-between">
                <Link to={`/stock-detail?symbol=${encodeURIComponent(it.thscode)}`}>
                  <p className="text-[13px] font-medium text-slate-100">{it.name}</p>
                </Link>
                <div className="text-right">
                  <p className={`font-mono text-base font-semibold ${pctTone(it.auction_pct)}`}>
                    {it.auction_pct > 0 ? '+' : ''}{it.auction_pct.toFixed(2)}%
                  </p>
                  <p className="text-[10px] text-slate-500">竞价涨幅</p>
                </div>
              </div>
              <div className="mt-1.5 flex flex-wrap gap-1.5">
                {it.tags.slice(0, 4).map(t => (
                  <span key={t} className="rounded border border-sky-500/30 bg-sky-500/10 px-1.5 py-0.5 text-[10px] text-sky-400">
                    {t}
                  </span>
                ))}
              </div>
              <div className="mt-2 grid grid-cols-3 gap-2 text-[11px] text-slate-500">
                <span>开盘占竞价 <span className={`font-mono ${pctTone(it.day0_oc * 100)}`}>{(it.day0_oc * 100).toFixed(1)}%</span></span>
                <span>当日 <span className={`font-mono ${pctTone(it.day0_pct * 100)}`}>{(it.day0_pct * 100).toFixed(2)}%</span></span>
                <span>次日 <span className="font-mono text-slate-300">{it.d1_pct != null ? `${(it.d1_pct * 100).toFixed(2)}%` : '—'}</span></span>
              </div>
            </li>
          ))}
        </ul>
      )}
    </PullToRefresh>
  )
}
