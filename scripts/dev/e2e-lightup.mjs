#!/usr/bin/env node
/**
 * 票19 E2E 点亮脚本（AC6 留证）：vendored TSP 桌面前端以本后端为唯一后端跑通 M1 全链。
 *
 * 步骤 = 前端真实操作路径的 API 形态：
 *   登录页 GET /api/auth/status（经 vite 代理，证明前端接线）→ 首次 setup {password}
 *   → 会话生效（/api/auth/me=统一认证链 admin）→ 启动加载（settings/preferences/capabilities）
 *   → 日K（GET /api/kline/daily 真实 TSP 分区数据）→ 分时（GET /api/kline/minute 经
 *   mock TickFlow 回源落盘）→ SSE /api/intraday/stream 收 quotes_updated →
 *   /api/intraday/refresh 手动刷新 → 未登录 401 全局跳登录语义。
 *
 * 用法: node scripts/dev/e2e-lightup.mjs
 * 环境: BACKEND_BASE(默认 http://127.0.0.1:8080) FRONTEND_BASE(默认 http://127.0.0.1:5173)
 *       E2E_PASSWORD(默认 lightup-19-pass) E2E_SYMBOL(默认 600519.SH)
 */
const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'
const FRONTEND = process.env.FRONTEND_BASE || 'http://127.0.0.1:5173'
const PASSWORD = process.env.E2E_PASSWORD || 'lightup-19-pass'
const SYMBOL = process.env.E2E_SYMBOL || '600519.SH'

const results = []
let sessionCookie = ''

function pass(step, detail) {
  results.push(true)
  console.log(`[PASS] ${step}${detail ? ` — ${detail}` : ''}`)
}
function fail(step, detail) {
  results.push(false)
  console.log(`[FAIL] ${step}${detail ? ` — ${detail}` : ''}`)
}

async function call(base, path, { method = 'GET', body, useCookie = true } = {}) {
  const headers = { 'Content-Type': 'application/json' }
  if (useCookie && sessionCookie) headers['Cookie'] = sessionCookie
  const res = await fetch(base + path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    redirect: 'manual',
  })
  const setCookie = res.headers.getSetCookie?.() || []
  for (const c of setCookie) {
    const pair = c.split(';')[0]
    if (/^(SESSION|JSESSIONID)=/.test(pair)) sessionCookie = pair
  }
  const text = await res.text()
  let json = null
  try { json = JSON.parse(text) } catch { /* 非 JSON（如 vite 首页 HTML） */ }
  return { status: res.status, json, text }
}

async function main() {
  // 1. 前端 dev server 可达（vite 托管 TSP 前端首页）
  {
    const r = await call(FRONTEND, '/', { useCookie: false })
    if (r.status === 200) {
      pass('1 前端首页经 vite 可达 (GET / → 200)', FRONTEND)
    } else fail('1 前端首页经 vite 可达', `status=${r.status}`)
  }
  // 2. 登录页首探：auth/status 经 vite 代理（未登录 → configured=false → 前端进入「设置访问密码」）
  {
    sessionCookie = ''
    const r = await call(FRONTEND, '/api/auth/status', { useCookie: false })
    if (r.status === 200 && r.json && typeof r.json.configured === 'boolean') {
      pass('2 登录页首探 /api/auth/status（vite 代理 → 后端）', `configured=${r.json.configured} authenticated=${r.json.authenticated}`)
    } else fail('2 登录页首探 /api/auth/status', `status=${r.status}`)
  }
  // 3. 首次 setup（TSP「设置访问密码」页形态 {password} → 统一账号注册 + 会话）
  //
  // M103：本步骤语义上是「全新空库首次部署」验收——库已初始化时
  // /api/auth/setup 会如实拒绝（409/400「已设置」），此时后续断言全部失去前提。
  // 原脚本不做区分，在已初始化部署上整片红，掩盖了真正的问题。
  // 改为：已初始化 → 明确 SKIP 并提示用 e2e-mobile/monitor 等常规套件；
  // 未初始化 → 照原流程验收 setup 链。
  let freshSetup = false
  {
    const st = await call(FRONTEND, '/api/auth/status', { useCookie: false })
    if (st.json?.configured === true) {
      console.log('[SKIP] 库已初始化（auth/status configured=true）——'
        + 'e2e-lightup 是「首次部署」验收脚本，请用 e2e-mobile / e2e-monitor / e2e-screener 等常规套件')
      const total0 = results.length
      const passed0 = results.filter(Boolean).length
      console.log('—'.repeat(60))
      console.log(`E2E RESULT: SKIP (${passed0}/${total0} 已跑步骤通过；首次部署链未验收)`)
      process.exit(0)
    }
    const r = await call(FRONTEND, '/api/auth/setup', { method: 'POST', body: { password: PASSWORD }, useCookie: false })
    if (r.status === 200 && r.json?.ok === true && sessionCookie) {
      freshSetup = true
      pass('3 首次设密码 POST /api/auth/setup {password} → {ok:true} + 会话 Cookie', `cookie=${sessionCookie.split('=')[0]}`)
    } else fail('3 首次设密码', `status=${r.status} body=${JSON.stringify(r.json)}`)
  }
  // 4. 会话生效（首次 setup 建的是 admin 账号；后续断言以实际账号为准）
  {
    const r = await call(BACKEND, '/api/auth/me')
    const name = r.json?.data?.username
    if (r.status === 200 && typeof name === 'string' && name.length > 0 && (freshSetup ? name === 'admin' : true)) {
      pass('4 会话生效：GET /api/auth/me', `user=${name} role=${r.json.data.role}`)
    } else fail('4 会话生效 /api/auth/me', `status=${r.status} body=${JSON.stringify(r.json)}`)
  }
  // 5. 启动加载：settings + preferences（Layout/守卫/SSE 开关依赖）
  {
    const s = await call(BACKEND, '/api/settings')
    const p = await call(BACKEND, '/api/settings/preferences')
    if (s.status === 200 && s.json?.onboarding_completed === true
      && p.status === 200 && p.json?.realtime_quotes_enabled === true
      && 'sse_refresh_pages' in p.json) {
      pass('5 启动加载 /api/settings + /api/settings/preferences（onboarding 跳过、SSE 刷新开启）')
    } else fail('5 启动加载 settings/preferences', `settings=${s.status} prefs=${p.status}`)
  }
  // 6. 日K页：真实 TSP 历史分区数据
  {
    const r = await call(BACKEND, `/api/kline/daily?symbol=${SYMBOL}&days=30`)
    const rows = r.json?.rows || []
    if (r.status === 200 && rows.length >= 20 && rows[0].date && typeof rows[0].close === 'number') {
      pass(`6 日K GET /api/kline/daily?symbol=${SYMBOL}&days=30 → ${rows.length} 根（真实 TSP 分区）`,
        `${rows[0].date} ~ ${rows[rows.length - 1].date} close=${rows[rows.length - 1].close}`)
    } else fail('6 日K daily', `status=${r.status} rows=${rows.length}`)
  }
  // 7. 日K批量（自选表批量形态）
  {
    const r = await call(BACKEND, '/api/kline/daily-batch', { method: 'POST', body: { symbols: [SYMBOL, '000001.SZ'], days: 12 } })
    const keys = Object.keys(r.json?.data || {})
    if (r.status === 200 && keys.length === 2 && keys.every(k => r.json.data[k].length > 0)) {
      pass('7 日K批量 POST /api/kline/daily-batch → 2 标的全命中', `symbols=${keys.join(',')}`)
    } else fail('7 日K批量 daily-batch', `status=${r.status} keys=${keys.length}`)
  }
  // 8. 分时：单日分钟K（本地未命中 → mock TickFlow 回源 → Parquet 落盘读回）
  {
    const r = await call(BACKEND, `/api/kline/minute?symbol=${SYMBOL}`)
    const rows = r.json?.rows || []
    if (r.status === 200 && rows.length > 0 && /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/.test(rows[0].datetime)) {
      pass(`8 分时 GET /api/kline/minute?symbol=${SYMBOL} → ${rows.length} 根分钟K（mock TickFlow 回源落盘）`,
        `date=${r.json.date} 首=${rows[0].datetime}`)
    } else fail('8 分时 minute', `status=${r.status} rows=${rows.length}`)
  }
  // 9. 分时批量 + 本地优先（8 落盘后应全命中本地）
  {
    const r = await call(BACKEND, '/api/kline/minute-batch', { method: 'POST', body: { symbols: [SYMBOL], prefer_local: true } })
    const rows = r.json?.data?.[SYMBOL] || []
    if (r.status === 200 && rows.length > 0 && r.json.full_minute_local === true) {
      pass(`9 分时批量 POST /api/kline/minute-batch（prefer_local）→ ${rows.length} 根全命中本地`, `full_minute_local=true`)
    } else fail('9 分时批量 minute-batch', `status=${r.status} rows=${rows.length} full=${r.json?.full_minute_local}`)
  }
  // 10. 多日分时（minute-range 本地分区）
  {
    const r = await call(BACKEND, `/api/kline/minute-range?symbol=${SYMBOL}&days=10`)
    const sessions = r.json?.sessions || []
    if (r.status === 200 && sessions.length >= 1) {
      pass(`10 多日分时 GET /api/kline/minute-range → ${sessions.length} 个会话`, `source=${r.json.source}`)
    } else fail('10 多日分时 minute-range', `status=${r.status} sessions=${sessions.length}`)
  }
  // 11. 证券搜索（自选添加对话框形态）
  {
    const r = await call(BACKEND, `/api/kline/instruments/search?q=${encodeURIComponent(SYMBOL)}&limit=20`)
    if (r.status === 200 && (r.json?.results || []).some(x => x.symbol === SYMBOL)) {
      pass('11 证券搜索 GET /api/kline/instruments/search → 命中', `results=${r.json.results.length}`)
    } else fail('11 证券搜索', `status=${r.status}`)
  }
  // 12. 行情轮询服务状态（Dashboard 顶栏行情指示）
  {
    const r = await call(BACKEND, '/api/intraday/status')
    if (r.status === 200 && r.json?.running === true && r.json?.enabled === true) {
      pass('12 行情状态 GET /api/intraday/status → running=true', `interval=${r.json.interval_s}s symbols=${r.json.symbol_count}`)
    } else fail('12 行情状态', `status=${r.status} body=${JSON.stringify(r.json)}`)
  }
  // 13. SSE 实时流：等待 quotes_updated（前端全局刷新信号）
  {
    const got = await new Promise((resolve) => {
      const ctrl = new AbortController()
      const timer = setTimeout(() => ctrl.abort(), 30000)
      fetch(BACKEND + '/api/intraday/stream', {
        headers: { Accept: 'text/event-stream', Cookie: sessionCookie },
        signal: ctrl.signal,
      }).then(async (res) => {
        if (res.status !== 200) { clearTimeout(timer); ctrl.abort(); return resolve({ status: res.status, event: null }) }
        const reader = res.body.getReader()
        const decoder = new TextDecoder()
        let buf = ''
        let event = null
        const hardDeadline = setTimeout(() => ctrl.abort(), 29000)
        try {
          while (true) {
            const { done, value } = await reader.read()
            if (done) break
            buf += decoder.decode(value, { stream: true })
            if (/^event:\s*quotes_updated/m.test(buf)) { event = 'quotes_updated'; break }
          }
        } catch { /* abort */ }
        clearTimeout(hardDeadline)
        clearTimeout(timer)
        ctrl.abort()
        resolve({ status: res.status, event })
      }).catch((e) => { clearTimeout(timer); resolve({ status: 0, event: null, error: String(e) }) })
    })
    if (got.event === 'quotes_updated') {
      pass('13 SSE GET /api/intraday/stream → 收到 event: quotes_updated（行情刷新推送）')
    } else fail('13 SSE quotes_updated', `status=${got.status} event=${got.event} err=${got.error || '-'}`)
  }
  // 14. 手动刷新（Dashboard 刷新按钮形态）
  {
    const r = await call(BACKEND, '/api/intraday/refresh', { method: 'POST', body: {} })
    if (r.status === 200 && r.json?.status === 'ok' && r.json.quotes > 0) {
      pass('14 手动刷新 POST /api/intraday/refresh → ok', `quotes=${r.json.quotes}`)
    } else fail('14 手动刷新', `status=${r.status} body=${JSON.stringify(r.json)}`)
  }
  // 15. 未登录 401（前端全局跳登录语义）
  {
    const r = await call(BACKEND, `/api/kline/daily?symbol=${SYMBOL}`, { useCookie: false })
    r.status === 401
      ? pass('15 未登录访问受保护端点 → 401（前端全局拦截跳登录）')
      : fail('15 未登录 401', `status=${r.status}`)
  }

  const total = results.length
  const passed = results.filter(Boolean).length
  console.log('—'.repeat(60))
  console.log(`E2E RESULT: ${passed === total ? 'PASS' : 'FAIL'} (${passed}/${total})`)
  process.exit(passed === total ? 0 : 1)
}

main().catch((e) => {
  console.error('[FATAL]', e)
  process.exit(1)
})
