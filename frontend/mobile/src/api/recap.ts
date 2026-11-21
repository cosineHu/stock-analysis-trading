// 复盘数据 API（mobile-recap 票）：MarketRecapTspController 2 个只读端点协议
// 镜像（桌面 custom/review 的数据面部分；AI 流式复盘报告端点后端未移植，
// 本页不涉及）。口径注意：龙虎榜 change/net_rate/buy_value 等为**比例/元**，
// 竞价对标 auction_pct 为**百分数**、day0_pct/d1_pct 为比例——前端展示
// 各自换算（比例 ×100）。null 字段如实（d1_pct 次日未到/缺源，ADR-0003）。
import { apiGet } from './client'
import { parseRecapAnalyzeEvent } from '../lib/recapStream'
import type { RecapAnalyzeEvent } from '../lib/recapStream'

export interface DragonStockItem {
  /** 可转债/B股等无对应 A 股代码时为 **null**（后端缺源如实，ADR-0003）——渲染须判空 */
  thscode: string | null
  ticker: string
  name: string
  /** 当日涨跌幅（比例，0.1 = 10%） */
  change: number
  /** 净买额（元，负=净卖） */
  net_value: number
  /** 净买占比（比例） */
  net_rate: number
  /** 买入额（元） */
  buy_value: number
  /** 卖出额（元） */
  sell_value: number
  /** 龙虎榜热度排名（转债等无排名为 null） */
  hot_rank: number | null
  /** 概念标签（fuyao 原样透传；缺 → null，ADR-0003 不造） */
  concept_list: string[] | null
  /** 昨日连板数（enriched T-1 分区推导；分区缺/不在盘 → null） */
  prev_boards: number | null
  /** 连板状态标注：首板/N连板/昨日首板/昨N连板；两分区皆无板 → null（M17-P1） */
  ladder_note: string | null
}

export interface DragonBoard {
  trade_date: string
  count: number
  stock_count: number
  stock_items: DragonStockItem[]
}

export interface HotMoneyGroup {
  /** 游资席位名（如 佛山系） */
  name: string
  /** 该席位当日总买入（元） */
  buying: number
  rows: DragonStockItem[]
}

export interface DragonTiger {
  requested_date: string | null
  state: string
  trade_date: string
  all: DragonBoard
  org: DragonBoard
  hot_money: { trade_date: string; count: number; hot_money_items: HotMoneyGroup[] }
}

export interface AuctionItem {
  thscode: string
  ticker: string
  name: string
  /** 竞价涨幅（**百分数**，10.1 = 10.1%） */
  auction_pct: number
  /** 概念标签 */
  tags: string[]
  /** 当日开盘占竞价比（比例） */
  day0_oc: number
  /** 当日涨幅（比例） */
  day0_pct: number
  /** 次日涨幅（比例；未到/缺源 null） */
  d1_pct: number | null
}

export interface AuctionBenchmark {
  requested_date: string | null
  state: string
  trade_date: string
  count: number
  items: AuctionItem[]
}

export interface RecapAnalyzeBody {
  as_of?: string
  focus?: string
}

/**
 * AI 复盘分析流（M61 移动消费面）：POST /api/market-recap/analyze NDJSON 逐行
 * yield（assistantChatStream 同构读取器；解析语义在 lib/recapStream.ts 纯函数，
 * node:test 锁）。HTTP 非 200 抛错（detail/message 透传）。
 */
export async function* recapAnalyzeStream(
  body: RecapAnalyzeBody,
  signal?: AbortSignal,
): AsyncGenerator<RecapAnalyzeEvent> {
  const res = await fetch('/api/market-recap/analyze', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal,
  })
  if (!res.ok) {
    let detail = ''
    try {
      const parsed = JSON.parse(await res.text()) as { detail?: string; message?: string }
      detail = parsed.detail ?? parsed.message ?? ''
    } catch { /* 忽略解析失败走状态码文案 */ }
    throw new Error(detail || `AI 复盘请求失败: ${res.status}`)
  }
  if (!res.body) throw new Error('响应无 body')
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buf = ''
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    buf += decoder.decode(value, { stream: true })
    const lines = buf.split('\n')
    buf = lines.pop() ?? ''
    for (const line of lines) {
      const ev = parseRecapAnalyzeEvent(line)
      if (ev) yield ev
    }
  }
  if (buf.trim()) {
    const ev = parseRecapAnalyzeEvent(buf)
    if (ev) yield ev
  }
}

export const recapApi = {
  /** GET /api/market-recap/dragon-tiger?date=（缺省=最近交易日） */
  dragonTiger: (date?: string) =>
    apiGet<DragonTiger>(`/market-recap/dragon-tiger${date ? `?date=${date}` : ''}`),
  /** GET /api/market-recap/auction-benchmark?date=（缺省=最近交易日） */
  auctionBenchmark: (date?: string) =>
    apiGet<AuctionBenchmark>(`/market-recap/auction-benchmark${date ? `?date=${date}` : ''}`),
}
