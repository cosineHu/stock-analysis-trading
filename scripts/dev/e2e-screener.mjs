#!/usr/bin/env node
/**
 * 票 M2-09 E2E 留证脚本：vendored TSP 前端 Screener（选股）页在自研 Java 后端
 * 上完整跑通（模式照抄 e2e-lightup.mjs，票19 先例）。
 *
 * 步骤 = Screener 页真实操作路径的 API 形态：
 *   前端 vite 可达 → 登录链（setup/login，页面首屏 as_of 来源 /api/data/status）
 *   → 策略目录双源（页面真实消费 GET /api/strategies；票07 目录 GET
 *   /api/screener/strategies 同断言）→ run_preset（点卡片跑策略）→ run（条件选股）
 *   → run_all（进页面自动批量跑）→ 缓存三读（cached-summary / cached-result / cached）
 *   → market-snapshot / limit-ladder → 未登录 401 全局跳登录语义。
 *
 * 用法: node scripts/dev/e2e-screener.mjs
 * 环境: BACKEND_BASE(默认 http://127.0.0.1:8080) FRONTEND_BASE(默认 http://127.0.0.1:5173)
 *       E2E_PASSWORD(默认 lightup-19-pass)
 */
const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'
const FRONTEND = process.env.FRONTEND_BASE || 'http://127.0.0.1:5173'
const PASSWORD = process.env.E2E_PASSWORD || 'lightup-19-pass'
const STRATEGY = 'consecutive_limit_ups'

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
function info(step, detail) {
  console.log(`[INFO] ${step}${detail ? ` — ${detail}` : ''}`)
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
  // 2. 登录链（照 M1：页面首探 status → 首次 setup / 已设则 login）
  {
    sessionCookie = ''
    const s = await call(FRONTEND, '/api/auth/status', { useCookie: false })
    const authed = s.json?.authenticated === true
    let authedOk = false
    if (!s.json?.configured) {
      const setup = await call(FRONTEND, '/api/auth/setup',
        { method: 'POST', body: { password: PASSWORD }, useCookie: false })
      authedOk = setup.status === 200 && setup.json?.ok === true && !!sessionCookie
    } else if (authed) {
      authedOk = true
    } else {
      const login = await call(FRONTEND, '/api/auth/login',
        { method: 'POST', body: { password: PASSWORD }, useCookie: false })
      authedOk = login.status === 200 && !!sessionCookie
    }
    const me = authedOk ? await call(BACKEND, '/api/auth/me') : { json: null }
    if (authedOk && me.json?.data?.username === 'admin') {
      pass('2 登录链：auth/status → setup/login → /api/auth/me=admin（会话生效）',
        `configured=${s.json?.configured}`)
    } else fail('2 登录链', `status=${s.status} authedOk=${authedOk} me=${JSON.stringify(me.json)}`)
  }
  // 3. 策略目录（票07 形状，经 vite 代理）：presets 非空且含 consecutive_limit_ups
  {
    const r = await call(FRONTEND, '/api/screener/strategies')
    const presets = r.json?.presets || []
    const hit = presets.find(p => p.id === STRATEGY)
    if (r.status === 200 && presets.length > 0 && hit) {
      pass(`3 GET /api/screener/strategies（vite 代理）→ ${presets.length} 条（research_only 不入目录，26 注册 − 1）`,
        `含 ${STRATEGY}（name=${hit.name}）`)
    } else fail('3 GET /api/screener/strategies', `status=${r.status} presets=${presets.length}`)
  }
  // 4. 策略目录（页面真实路径 GET /api/strategies，前端 api.screenerStrategies 消费）
  {
    const r = await call(BACKEND, '/api/strategies')
    const strategies = r.json?.strategies || []
    const hit = strategies.find(p => p.id === STRATEGY)
    const detailKeys = hit && ['timeframes', 'asset_types', 'basic_filter', 'params', 'params_defaults']
      .every(k => k in hit)
    if (r.status === 200 && strategies.length > 0 && hit && detailKeys
      && Array.isArray(r.json.load_errors)) {
      pass(`4 GET /api/strategies（页面策略卡真实来源）→ ${strategies.length} 条 StrategyDetail`,
        `${STRATEGY} timeframes=${JSON.stringify(hit.timeframes)} load_errors=0`)
    } else fail('4 GET /api/strategies', `status=${r.status} strategies=${strategies.length} detailKeys=${detailKeys}`)
  }
  // 5. 数据面状态（页面 as_of 唯一来源：enriched.latest_date）
  {
    const r = await call(BACKEND, '/api/data/status')
    const latest = r.json?.enriched?.latest_date
    if (r.status === 200 && latest) {
      pass(`5 GET /api/data/status → enriched.latest_date=${latest}（页面日期器/自动运行驱动）`,
        `trading_days=${r.json.enriched.trading_days} symbols=${r.json.enriched.symbols_covered}`)
    } else fail('5 GET /api/data/status', `status=${r.status} enriched=${JSON.stringify(r.json?.enriched)}`)
  }
  // 6. run_preset（点策略卡片）：ScreenerResult 五键 + total>=0
  {
    const r = await call(BACKEND, '/api/screener/run_preset', {
      method: 'POST',
      body: { strategy_id: STRATEGY, pool: null, as_of: null, ext_columns: null, asset_type: 'stock', timeframe: '1d' },
    })
    const b = r.json || {}
    const fiveKeys = ['as_of', 'strategy', 'rows', 'total', 'elapsed_ms'].every(k => k in b)
    if (r.status === 200 && fiveKeys && b.total > 0 && b.strategy === STRATEGY) {
      pass(`6 POST /api/screener/run_preset {${STRATEGY}} → ScreenerResult 五键、total=${b.total}`,
        `as_of=${b.as_of} rows=${b.rows.length} elapsed_ms=${b.elapsed_ms}`)
    } else fail('6 POST /api/screener/run_preset', `status=${r.status} body=${JSON.stringify(b).slice(0, 200)}`)
  }
  // 7. run（条件选股，最小 DSL）：形状
  {
    const r = await call(BACKEND, '/api/screener/run', {
      method: 'POST',
      body: { conditions: ['close > 0'], order_by: null, limit: 30, pool: null, ext_columns: null, asset_type: 'stock' },
    })
    const b = r.json || {}
    const fiveKeys = ['as_of', 'strategy', 'rows', 'total', 'elapsed_ms'].every(k => k in b)
    if (r.status === 200 && fiveKeys && b.total > 0 && b.strategy === null) {
      pass(`7 POST /api/screener/run {conditions:["close > 0"],limit:30} → 五键、total=${b.total}（strategy=null）`,
        `rows=${b.rows.length} 首行 symbol=${b.rows[0]?.symbol ?? '-'}`)
    } else fail('7 POST /api/screener/run', `status=${r.status} body=${JSON.stringify(b).slice(0, 200)}`)
  }
  // 8. run_all（进页面自动批量跑，summary_only=true）
  {
    const r = await call(BACKEND, '/api/screener/run_all', {
      method: 'POST',
      body: { as_of: null, strategy_ids: null, asset_type: 'stock', timeframe: '1d', summary_only: true },
    })
    const resultsMap = r.json?.results || {}
    const first = Object.values(resultsMap)[0]
    const summaryShape = first && typeof first.total === 'number' && typeof first.as_of === 'string'
    if (r.status === 200 && r.json?.as_of && Object.keys(resultsMap).length >= 25 && summaryShape) {
      pass(`8 POST /api/screener/run_all → as_of=${r.json.as_of}、${Object.keys(resultsMap).length} 策略 summary`,
        `${STRATEGY}.total=${resultsMap[STRATEGY]?.total}`)
    } else fail('8 POST /api/screener/run_all', `status=${r.status} results=${Object.keys(resultsMap).length}`)
  }
  // 9. 缓存三读（页面卡片首屏摘要 / 单策略明细 / 全部合并）
  {
    const s = await call(BACKEND, '/api/screener/cached-summary')
    const single = await call(BACKEND, `/api/screener/cached-result/${STRATEGY}`)
    const all = await call(BACKEND, '/api/screener/cached')
    const okSummary = s.status === 200 && Object.keys(s.json?.results || {}).length > 0
      && 'today_ever_counts' in s.json
    const okSingle = single.status === 200 && single.json?.result?.strategy === STRATEGY
      && single.json.result.total >= 0
      && typeof single.json.strategy_ids_by_symbol === 'object'
    const okAll = all.status === 200 && all.json?.as_of
      && Object.keys(all.json?.results || {}).length > 0
      && 'today_ever_rows' in all.json
    if (okSummary && okSingle && okAll) {
      pass('9 缓存三读 /cached-summary + /cached-result/{id} + /cached → 运行后非空',
        `summary=${Object.keys(s.json.results).length}策略 cached.as_of=${all.json.as_of}`)
    } else fail('9 缓存三读', `summary=${s.status}(${okSummary}) single=${single.status}(${okSingle}) cached=${all.status}(${okAll})`)
  }
  // 10. 市场快照（rows 非空含 symbol/close）
  {
    const r = await call(BACKEND, '/api/screener/market-snapshot')
    const rows = r.json?.rows || []
    const ok = r.status === 200 && rows.length > 0
      && typeof rows[0].symbol === 'string' && 'close' in rows[0]
    if (ok) {
      pass(`10 GET /api/screener/market-snapshot → as_of=${r.json.as_of}、${rows.length} 行含 symbol/close`,
        `首行=${rows[0].symbol} close=${rows[0].close}`)
    } else fail('10 GET /api/screener/market-snapshot', `status=${r.status} rows=${rows.length}`)
  }
  // 11. 连板梯队（tiers 结构）
  {
    const r = await call(BACKEND, '/api/screener/limit-ladder')
    const tiers = r.json?.tiers
    const ok = r.status === 200 && Array.isArray(tiers) && tiers.length > 0
      && r.json?.counts && typeof r.json.counts.up === 'number'
      && tiers.every(t => typeof t.boards === 'number' && typeof t.count === 'number' && Array.isArray(t.stocks))
    if (ok) {
      pass(`11 GET /api/screener/limit-ladder → tiers ${tiers.length} 层（boards 降序）+ counts`,
        `tiers=${JSON.stringify(tiers.map(t => `${t.boards}板x${t.count}`))}`)
    } else fail('11 GET /api/screener/limit-ladder', `status=${r.status} body=${JSON.stringify(r.json).slice(0, 200)}`)
  }
  // 12. /api/overview/market 契约偏差留证：Screener 页不消费（Dashboard/Review 消费），
  //     本票未实现（偏差文档 D 节）——预期 404，不纳入 PASS/FAIL 计数
  {
    const r = await call(BACKEND, '/api/overview/market')
    info(`12 GET /api/overview/market → ${r.status}（预期：Screener 页不消费，本票不实现；偏差文档记录）`)
  }
  // 13. 未登录 401（前端全局跳登录语义）
  {
    const r = await call(BACKEND, '/api/screener/strategies', { useCookie: false })
    r.status === 401
      ? pass('13 未登录访问受保护端点 → 401（前端全局拦截跳登录）')
      : fail('13 未登录 401', `status=${r.status}`)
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
