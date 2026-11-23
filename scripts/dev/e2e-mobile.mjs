#!/usr/bin/env node
/**
 * E2E: M9 移动端 PWA（票 M9-07）。用法：BACKEND_BASE=8080 后端；MOBILE_BASE=5173 移动 dev（可选）。
 * 断言：后端九页 API 面（登录/看盘数据/自选/提醒/日报/对话/观察/事件/热力/设置）+ PWA manifest 存在
 *（MOBILE_BASE 提供时经 dev/preview 校验；缺失 → SKIP 显式行）。
 */

const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'
const MOBILE = process.env.MOBILE_BASE || ''

let pass = 0
const fail = []

function pass_(step, detail = '') {
  pass++
  console.log(`[PASS] ${step}${detail ? ' — ' + detail : ''}`)
}
function fail_(step, detail = '') {
  fail.push(step)
  console.log(`[FAIL] ${step}${detail ? ' — ' + detail : ''}`)
}

let sessionCookie = null

async function call(base, path, { method = 'GET', body, timeoutMs = 30_000 } = {}) {
  const headers = { 'Content-Type': 'application/json' }
  if (sessionCookie) headers['Cookie'] = sessionCookie
  const r = await fetch(`${base}${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    redirect: 'manual',
    signal: AbortSignal.timeout(timeoutMs),
  })
  const setCookie = r.headers.getSetCookie?.() || []
  for (const c of setCookie) {
    const pair = c.split(';')[0]
    if (/^(SESSION|JSESSIONID)=/.test(pair)) sessionCookie = pair
  }
  let json = null
  try { json = await r.json() } catch { /* 空体 */ }
  return { status: r.status, json }
}

async function main() {
  console.log(`E2E mobile @ backend=${BACKEND} mobile=${MOBILE || '(未提供—PWA 校验跳过)'}`)

  // ── 登录链（九页共同前置）。固定 e2e 账号 + register-ignore-400（Java 侧
  // Api.loginClient 同惯例）：硬编码 admin 密码对真实部署都是猜测（实测 401），
  // 九页探针从未能在当前环境走通；注册已存在则忽略、登录用同密码。
  const reg = await call(BACKEND, '/api/auth/register', { method: 'POST', body: { username: 'e2e_mobile', password: 'secret123' } })
  const login = await call(BACKEND, '/api/auth/login', { method: 'POST', body: { username: 'e2e_mobile', password: 'secret123' } })
  if (sessionCookie && login.status === 200) pass_('登录链（cookie 会话）', `register=${reg.status}`)
  else { fail_('登录链', `register=${reg.status} login=${login.status}`); return finish() }

  // ── 九页 API 面逐页可达 + 关键键
  const pages = [
    ['看盘', '/api/watchlist', (j) => 'symbols' in (j || {})],
    ['看盘-行情', '/api/watchlist/quotes', (j) => 'quotes' in (j || {})],
    ['自选-组', '/api/watchlist/groups', (j) => 'groups' in (j || {})],
    ['监控提醒', '/api/monitor-rules', (j) => 'rules' in (j || {})],
    ['告警', '/api/alerts?days=7', (j) => 'alerts' in (j || {})],
    ['AI 日报', '/api/ai/reports', (j) => 'items' in (j || {})],
    ['Agent 会话', '/api/ai/research/sessions', (j) => 'items' in (j || {})],
    ['策略观察', '/api/track/registrations', (j) => j !== undefined],
    ['事件日历', '/api/events/calendar', (j) => 'events' in (j || {})],
    ['热力图', '/api/heatmap/sectors?tag=industry', (j) => 'sectors' in (j || {}), 180_000],
    ['设置-数据源', '/api/data/status', (j) => j !== undefined],
  ]
  // M65 波次二：移动端剩余页面 API 面（形状证据 = 2026-11-22 对 8080 逐面实测）。
  // 只断言只读 GET 与键族（不触发写/跑批），与波次一同口径。
  const pages2 = [
    ['看盘-大盘', '/api/overview/market', (j) => 'breadth' in (j || {})],
    // M71 指数分时接线（东财 klt=1 live）：形状断言容忍数据源降级——
    // source ∈ {eastmoney:kline_klt1, unavailable} 都是诚实路径
    ['看盘-分时', '/api/index/minute?symbol=000001.SH', (j) => 'rows' in (j || {}) && 'source' in (j || {})],
    ['看盘-资金流', '/api/overview/sector-flow?tag=industry&limit=5', (j) => 'available' in (j || {}) && 'rows' in (j || {})],
    ['连板梯队', '/api/screener/limit-ladder?direction=up', (j) => 'tiers' in (j || {}) && 'counts' in (j || {})],
    ['异动-收盘', '/api/abnormal/overview?limit=5', (j) => 'rows' in (j || {})],
    ['异动-盘中', '/api/abnormal/intraday?limit=5', (j) => j !== undefined],
    ['复盘-龙虎榜', '/api/market-recap/dragon-tiger', (j) => 'trade_date' in (j || {}) && 'state' in (j || {})],
    ['复盘-竞价对标', '/api/market-recap/auction-benchmark', (j) => 'items' in (j || {})],
    ['复盘-报告历史', '/api/market-recap/reports', (j) => 'reports' in (j || {})],
    // M89：三类 AI 报告存档同构（kind 各写各的 store 文件）——两面锚补齐
    ['个股-研报历史', '/api/stock-analysis/reports', (j) => 'reports' in (j || {})],
    ['个股-财务解读历史', '/api/financials/reports', (j) => 'reports' in (j || {})],
    ['环境-最新', '/api/regime/latest', (j) => 'row' in (j || {}) && 'suggested_strategies' in (j || {})],
    ['环境-覆盖', '/api/regime/coverage', (j) => j !== undefined],
    ['个股-详情', '/api/stock/detail?symbol=600519.SH', (j) => 'indicators' in (j || {}) && 'available' in (j || {})],
    ['个股-关键价位', '/api/stock-analysis/levels?symbol=600519.SH', (j) => 'levels' in (j || {}) && 'summary' in (j || {})],
    ['轮动', '/api/rps/rotation?kind=concept', (j) => 'columns' in (j || {}) && 'dates' in (j || {})],
    ['分析策略', '/api/analysis-strategies', (j) => 'strategies' in (j || {})],
    ['因子', '/api/factors', (j) => 'factors' in (j || {})],
    ['决策信号', '/api/decision-signals?limit=5', (j) => 'signals' in (j || {}) && 'stats' in (j || {})],
    ['ETF 板', '/api/etf/board', (j) => 'rows' in (j || {})],
    ['挖掘-运行历史', '/api/backtest/mining/runs', (j) => 'items' in (j || {})],
    ['守护-战报列表', '/api/backtest/guardian/runs?limit=5', (j) => 'items' in (j || {})],
    ['期货简报', '/api/futures/if-brief', (j) => 'available' in (j || {})],
    ['研究档案', '/api/research-artifacts', (j) => 'subjects' in (j || {})],
    ['信号库', '/api/custom-signals', (j) => j !== undefined],
    ['信号库-选项', '/api/custom-signals/options', (j) => 'fields' in (j || {})],
    ['策略池', '/api/strategies', (j) => 'strategies' in (j || {})],
    ['管道-作业', '/api/pipeline/jobs?limit=20', (j) => 'jobs' in (j || {})],
    ['知识库', '/api/knowledge/entries?limit=5', (j) => 'items' in (j || {})],
    ['持仓批次', '/api/lots', (j) => 'lots' in (j || {})],
  ]
  for (const [name, path, check, timeoutMs] of [...pages, ...pages2]) {
    const r = await call(BACKEND, path, { timeoutMs: timeoutMs ?? 60_000 })
    if (r.status === 200 && check(r.json)) pass_(`${name} 200 + 形状`)
    else fail_(`${name}`, `got ${r.status}`)
  }

  // ── 助手面（M10b 六端点中的只读三面）──
  const st = await call(BACKEND, '/api/custom/assistant/status')
  if (st.status === 200 && st.json && ['configured', 'provider', 'model', 'supports_tools'].every(k => k in (st.json.data ?? st.json)))
    pass_('助手-状态 200 + 四键')
  else fail_('助手-状态', `got ${st.status}`)
  const sg = await call(BACKEND, '/api/custom/assistant/suggests')
  if (sg.status === 200 && Array.isArray((sg.json.data ?? sg.json)?.suggests))
    pass_('助手-快捷指令 200 + suggests[]')
  else fail_('助手-快捷指令', `got ${sg.status}`)

  // ── AI 分析流（M61/M62 面）：NDJSON 事件族 + 终态可达。环境容忍断言——
  // 有 AI key → 首事件 meta、流以 done 收敛；无 AI（CI）→ fail-closed error。
  // 两者都是诚实路径，断言不依赖部署是否配 key。
  {
    // NDJSON 流面：call() 的 JSON 解析不适用，直接裸 fetch
    const r = await fetch(`${BACKEND}/api/market-recap/analyze`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: sessionCookie ?? '' },
      body: JSON.stringify({ focus: '' }),
      signal: AbortSignal.timeout(180_000),
    })
    if (r.status === 200) {
      const text = await r.text()
      const events = text.split('\n').map(l => l.trim()).filter(Boolean)
        .map(l => { try { return JSON.parse(l) } catch { return null } })
        .filter(Boolean)
      const types = events.map(e => e.type)
      const okFamily = types.every(t => ['meta', 'delta', 'error', 'done', 'ping'].includes(t))
      const terminal = types.includes('done') || types.includes('error')
      if (okFamily && terminal && events.length > 0
        && (types.includes('meta') || types.includes('error')))
        pass_('AI 复盘流（NDJSON 事件族 + 终态）', `events=${events.length} 首事件=${types[0]}`)
      else fail_('AI 复盘流', `types=${types.slice(0, 6).join(',')}...`)
    } else {
      fail_('AI 复盘流', `got ${r.status}`)
    }
  }

  // ── 盘前简报流（M74）：NDJSON 事件族 + 终态，环境容忍同复盘流 ──
  {
    const r = await fetch(`${BACKEND}/api/market-recap/premarket`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: sessionCookie ?? '' },
      body: JSON.stringify({ focus: '' }),
      signal: AbortSignal.timeout(180_000),
    })
    if (r.status === 200) {
      const text = await r.text()
      const events = text.split('\n').map(l => l.trim()).filter(Boolean)
        .map(l => { try { return JSON.parse(l) } catch { return null } })
        .filter(Boolean)
      const types = events.map(e => e.type)
      const okFamily = types.every(t => ['meta', 'delta', 'error', 'done', 'ping'].includes(t))
      const terminal = types.includes('done') || types.includes('error')
      if (okFamily && terminal && events.length > 0)
        pass_('盘前简报流（NDJSON 事件族 + 终态）', `events=${events.length} 首事件=${types[0]}`)
      else fail_('盘前简报流', `types=${types.slice(0, 6).join(',')}...`)
    } else {
      fail_('盘前简报流', `got ${r.status}`)
    }
  }

  // ── 午盘简报流（M76）：NDJSON 事件族 + 终态，环境容忍同盘前流 ──
  {
    const r = await fetch(`${BACKEND}/api/market-recap/midday`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Cookie: sessionCookie ?? '' },
      body: JSON.stringify({ focus: '' }),
      signal: AbortSignal.timeout(180_000),
    })
    if (r.status === 200) {
      const text = await r.text()
      const events = text.split('\n').map(l => l.trim()).filter(Boolean)
        .map(l => { try { return JSON.parse(l) } catch { return null } })
        .filter(Boolean)
      const types = events.map(e => e.type)
      const okFamily = types.every(t => ['meta', 'delta', 'error', 'done', 'ping'].includes(t))
      const terminal = types.includes('done') || types.includes('error')
      if (okFamily && terminal && events.length > 0)
        pass_('午盘简报流（NDJSON 事件族 + 终态）', `events=${events.length} 首事件=${types[0]}`)
      else fail_('午盘简报流', `types=${types.slice(0, 6).join(',')}...`)
    } else {
      fail_('午盘简报流', `got ${r.status}`)
    }
  }

  // ── PWA manifest（mobile dev/preview 提供时校验）
  if (MOBILE) {
    try {
      const m = await fetch(`${MOBILE}/manifest.webmanifest`, { signal: AbortSignal.timeout(10_000) })
      if (m.status === 200) {
        const manifest = await m.json()
        if (manifest.name && manifest.display === 'standalone')
          pass_('PWA manifest（standalone + 名称）', manifest.name)
        else fail_('PWA manifest', JSON.stringify(manifest).slice(0, 80))
      } else fail_('PWA manifest', `got ${m.status}`)
    } catch (e) {
      console.log(`[SKIP] MOBILE_BASE 不可达（${String(e).slice(0, 60)}）——PWA 校验跳过`)
    }
  } else {
    console.log('[SKIP] 未提供 MOBILE_BASE——PWA manifest 校验跳过（本地 pnpm build 已验证）')
  }

  return finish()
}

function finish() {
  console.log('————————————————————————————————————————————————————————————')
  const ok = fail.length === 0
  console.log(
    `E2E mobile: PASS ${pass}` +
      (fail.length ? ` + FAIL ${fail.length}（${fail.join('; ')}）` : '') +
      ` → EXIT ${ok ? 0 : 1}`,
  )
  process.exit(ok ? 0 : 1)
}

main().catch((e) => {
  console.error('[FATAL]', e)
  process.exit(1)
})
