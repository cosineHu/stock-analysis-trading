#!/usr/bin/env node
/**
 * 本地 TickFlow mock（票19 E2E 点亮留证用，无第三方依赖）。
 *
 * 契约（docs/api-contract.md §1.4 / backend TickFlowClient）：
 *   GET  /v1/klines/batch?symbols=a,b&period=1d|1m&count=N&adjust=none[&start_time&end_time]
 *        → {code:0, data:{sym:{timestamp:[ms], open:[], high:[], low:[], close:[], volume:[], amount:[]}}}
 *   POST /v1/quotes  体 {symbols:[...]}
 *        → {code:0, data:[{symbol,name,last_price,prev_close,open,high,low,volume,amount,timestamp}]}
 *
 * 行情价以固定步长漂移（REFRESH_JITTER），使 SSE 每轮推送可见变化。
 * 分钟K按北京时区生成 09:30-11:30 / 13:00-15:00 全日序列（EMA 假行情）。
 *
 * 用法: node scripts/dev/mock-tickflow.mjs [port=3019]
 * 环境变量: MOCK_BASE_PRICE(基准价, 默认 1500)
 */
import http from 'node:http'

const PORT = Number(process.argv[2] || process.env.MOCK_PORT || 3019)
const BASE_PRICE = Number(process.env.MOCK_BASE_PRICE || 1500)
let tick = 0

const symbols = (raw) => (raw || '').split(',').map(s => s.trim()).filter(Boolean)

/** 第 i 根K的假价格（确定性伪随机，避免每次漂移过大）。 */
function price(symIdx, i, offset = 0) {
  const wave = Math.sin((i % 60) / 9 + symIdx) * BASE_PRICE * 0.004
  const drift = Math.sin((tick + offset) / 5 + symIdx) * BASE_PRICE * 0.001
  return +(BASE_PRICE + symIdx * 7 + wave + drift).toFixed(2)
}

function minuteSlots() {
  const slots = []
  for (let h = 9; h <= 11; h++) {
    for (let m = 0; m < 60; m++) {
      if (h === 9 && m < 30) continue
      slots.push([h, m])
    }
  }
  for (let h = 13; h <= 14; h++) for (let m = 0; m < 60; m++) slots.push([h, m])
  slots.push([15, 0])
  return slots
}

/** 北京墙钟某日的分钟K序列（毫秒 epoch）。 */
function minuteBarsForDate(dateStr) {
  const slots = minuteSlots()
  return slots.map(([h, m]) => {
    const [y, mo, d] = dateStr.split('-').map(Number)
    // 16:01 北京 = 08:01 UTC → 仍是当天所在交易日的自然日
    return Date.UTC(y, mo - 1, d, h - 8, m, 0)
  })
}

function dailyTimestamps(endMs, count) {
  const out = []
  const day = 24 * 3600 * 1000
  // 从 endMs 往前取 count 个「工作日」戳（16:00 北京 = 08:00 UTC）
  let cursor = endMs
  while (out.length < count) {
    const dow = new Date(cursor).getUTCDay()
    if (dow !== 0 && dow !== 6) out.unshift(cursor)
    cursor -= day
  }
  return out
}

function dateStrOf(ms) {
  // 北京日期
  return new Date(ms + 8 * 3600 * 1000).toISOString().slice(0, 10)
}

function compactArrays(symIdx, stamps, period) {
  const open = [], high = [], low = [], close = [], volume = [], amount = []
  stamps.forEach((ts, i) => {
    const step = period === '1m' ? 1 : 6
    const base = price(symIdx, i * step)
    open.push(+((i === 0 ? base - 1 : price(symIdx, (i - 1) * step))).toFixed(2))
    high.push(+(base + 1.5).toFixed(2))
    low.push(+(base - 1.5).toFixed(2))
    close.push(base)
    volume.push(+(12000 + (i % 37) * 131).toFixed(0))
    amount.push(+(base * 12000).toFixed(0))
  })
  return { timestamp: stamps, open, high, low, close, volume, amount }
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, `http://127.0.0.1:${PORT}`)
  if (url.pathname === '/v1/klines/batch') {
    const syms = symbols(url.searchParams.get('symbols'))
    const period = url.searchParams.get('period') || '1d'
    const count = Math.max(1, Number(url.searchParams.get('count') || 12))
    const startMs = url.searchParams.get('start_time') ? Number(url.searchParams.get('start_time')) : null
    const endMs = url.searchParams.get('end_time') ? Number(url.searchParams.get('end_time')) : null
    const data = {}
    syms.forEach((sym, idx) => {
      let stamps
      if (period === '1m') {
        // endMs/startMs 覆盖的北京交易日 → 生成该日全日分钟序列，超出 count 截尾
        const end = endMs ?? (startMs ?? Date.now()) + 24 * 3600 * 1000
        const start = startMs ?? end - 24 * 3600 * 1000
        const days = new Set()
        // 覆盖区间涉及的北京日期（粗略枚举 ≤5 天）
        for (let t = start - 24 * 3600 * 1000; t <= end + 24 * 3600 * 1000; t += 24 * 3600 * 1000) {
          days.add(dateStrOf(t))
        }
        stamps = [...days].flatMap(d => minuteBarsForDate(d)).sort((a, b) => a - b)
          .filter(ts => (start == null || ts >= start) && (end == null || ts <= end))
        stamps = stamps.slice(-Math.max(count, 1))
      } else {
        stamps = dailyTimestamps(endMs ?? Date.now(), count)
      }
      data[sym] = compactArrays(idx, stamps, period)
    })
    res.writeHead(200, { 'Content-Type': 'application/json' })
    res.end(JSON.stringify({ code: 0, data }))
    return
  }
  if (url.pathname === '/v1/quotes' && req.method === 'POST') {
    let body = ''
    req.on('data', (c) => { body += c })
    req.on('end', () => {
      let syms = []
      try { syms = JSON.parse(body).symbols || [] } catch { syms = [] }
      tick++
      const rows = syms.map((sym, idx) => {
        const last = price(idx, 30, tick)
        const prev = +(last - 2.5).toFixed(2)
        return {
          symbol: sym,
          name: `MOCK-${sym}`,
          last_price: last,
          prev_close: prev,
          open: +(last - 1.2).toFixed(2),
          high: +(last + 1.8).toFixed(2),
          low: +(last - 2.2).toFixed(2),
          volume: 51383 + tick,
          amount: last * (51383 + tick),
          timestamp: Date.now(),
        }
      })
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ code: 0, data: rows }))
    })
    return
  }
  res.writeHead(404, { 'Content-Type': 'application/json' })
  res.end(JSON.stringify({ code: 404, message: `no route: ${req.method} ${url.pathname}` }))
})

server.listen(PORT, '127.0.0.1', () => {
  console.log(`[mock-tickflow] listening on http://127.0.0.1:${PORT} (base_price=${BASE_PRICE})`)
})
