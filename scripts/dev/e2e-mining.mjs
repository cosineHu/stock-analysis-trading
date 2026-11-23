#!/usr/bin/env node
/**
 * 票 M4.5-07 E2E 留证脚本：mining 全链（票01-06 落地面）在自研 Java 后端上
 * 完整跑通（模式照抄 e2e-backtest-factors.mjs，M4 票11 先例）。
 *
 * 步骤 = MiningWorkbench 页真实操作路径的 API 形态（ADR-0007 受管 sidecar）：
 *   登录链 → availability（eligible=true 翻转断言——M4 占位退役）→ config
 *   （三档门槛静态面）→ run 发起（真 worker：POST /runs → queued/running）→
 *   SSE 全事件流（queued→running→progress*→终态；Last-Event-ID 游标续传）→
 *   详情投影（_project_run 形状 + summary compact）→ result 投影（candidates
 *   +gate/correlation/regimes/telemetry，_project_result 镜像）→ promote
 *   （幂等：两次同 id）→ publish（达标门 409 MINING-GATE——exploratory 候选
 *   如实拒）→ cancel 协作链（cancelling→cancelled→再取消 400→result 422）→
 *   隔离（跨用户 404 不泄露存在性）→ 探针清理（promote 产物留证不清理——
 *   research_candidates 是用户资产面，非探针）。
 *
 * 离线口径（同 M4 G 节）：后端以 --app.pipeline.enabled=false 等离线参数启动；
 * 真实 TSP 数据目录只读挂载（enriched 241 分区，as_of=2026-09-04）。
 * sidecar 依赖（polars 等）须已装：python -m pip install -r
 * scripts/sidecar/requirements-mining.txt。
 *
 * 用法: node scripts/dev/e2e-mining.mjs
 * 环境: BACKEND_BASE(默认 http://127.0.0.1:8080) E2E_PASSWORD(默认 lightup-19-pass)
 */
const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'
const PASSWORD = process.env.E2E_PASSWORD || 'lightup-19-pass'

// 24 只沪深流动性样本（e2e-backtest-factors 同款——signature 稳定可复跑）
const SYMBOLS = [
  '600519.SH', '000001.SZ', '000002.SZ', '600036.SH', '601318.SH', '600030.SH',
  '600900.SH', '601899.SH', '600276.SH', '000333.SZ', '000651.SZ', '002415.SZ',
  '300750.SZ', '601012.SH', '600887.SH', '601166.SH', '600000.SH', '000858.SZ',
  '002594.SZ', '603259.SH', '688981.SH', '600028.SH', '601857.SH', '601398.SH',
]
const TERMINAL = new Set(['succeeded', 'succeeded_with_budget_exhausted', 'failed',
  'cancelled', 'interrupted', 'skipped_prerequisite'])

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
const sleep = (ms) => new Promise((res) => setTimeout(res, ms))

async function call(base, path, { method = 'GET', body, useCookie = true } = {}) {
  const headers = { 'Content-Type': 'application/json' }
  if (useCookie && sessionCookie) headers['Cookie'] = sessionCookie
  const res = await fetch(base + path, {
    method, headers,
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
  try { json = JSON.parse(text) } catch { /* 非 JSON 响应 */ }
  return { status: res.status, json, text }
}

/** SSE 读流到终态事件（fetch 流式；返回事件名序列 + 各事件 id）。 */
async function readSse(runId, lastEventId) {
  const headers = { Accept: 'text/event-stream' }
  if (lastEventId !== undefined) headers['Last-Event-ID'] = String(lastEventId)
  if (sessionCookie) headers['Cookie'] = sessionCookie
  const res = await fetch(`${BACKEND}/api/backtest/mining/runs/${runId}/events`, { headers })
  if (res.status !== 200) return { status: res.status, events: [], lastId: null }
  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  const events = []
  let lastId = null
  let eventName = null
  let buffer = ''
  const deadline = Date.now() + 600_000
  while (Date.now() < deadline) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    let idx
    while ((idx = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, idx).replace(/\r$/, '')
      buffer = buffer.slice(idx + 1)
      if (line.startsWith('event:')) eventName = line.slice(6).trim()
      else if (line.startsWith('id:')) lastId = line.slice(3).trim()
      else if (line === '' && eventName) {
        events.push(eventName)
        if (TERMINAL.has(eventName)) return { status: 200, events, lastId: Number(lastId ?? 0) }
        eventName = null
      }
    }
  }
  return { status: 200, events, lastId: Number(lastId ?? 0) }
}

const miningRequest = () => ({
  factor_names: ['momentum_20d'],
  strategy_ids: ['ma_golden_cross'],
  symbols: SYMBOLS,
  asset_type: 'stock',
  budget_profile: 'exploratory',
  forward_horizon: 5,
  max_combination_factors: 1,
  beam_width: 2,
  max_finalists: 2,
})

async function awaitTerminal(runId, seconds) {
  const deadline = Date.now() + seconds * 1000
  while (Date.now() < deadline) {
    const { status, json } = await call(BACKEND, `/api/backtest/mining/runs/${runId}`)
    if (status === 200 && TERMINAL.has(json?.status)) return json
    await sleep(500)
  }
  return null
}

async function main() {
  // ── 登录链（M103：固定 e2e 账号 register-ignore + login）
  //
  // 原写法 register/login 都打 'admin' + 默认密码——真实部署的 admin 密码不是
  // 默认值，且 admin 已存在（register 也建不出来），恒 401 后整脚本 exit 1。
  // 挖掘端点只需已认证用户（非 ADMIN），用固定账号即可。
  const username = process.env.E2E_USERNAME || 'e2e_mining'
  await call(BACKEND, '/api/auth/register', {
    method: 'POST', useCookie: false,
    body: { username, password: PASSWORD },
  })
  let r = await call(BACKEND, '/api/auth/login', {
    method: 'POST', useCookie: false,
    body: { username, password: PASSWORD },
  })
  r.status === 200 ? pass('登录链', `user=${username}`) : fail('登录链', `status=${r.status}`)
  if (r.status !== 200) return process.exit(1)

  // ── availability：eligible=true 翻转（票06②；M4 占位 eligible=false 退役）
  r = await call(BACKEND, '/api/backtest/mining/availability?asset_type=stock&budget_profile=exploratory')
  const elig = r.json
  ;(r.status === 200 && elig?.eligible === true && elig.trading_bars >= elig.required_bars)
    ? pass('availability eligible=true（真实数据面就绪）',
        `bars=${elig.trading_bars}/${elig.required_bars} folds=${elig.outer_folds}`)
    : fail('availability eligible=true', `status=${r.status} body=${JSON.stringify(elig)?.slice(0, 160)}`)

  // ── config：三档门槛静态面（票05③）
  r = await call(BACKEND, '/api/backtest/mining/config')
  const gates = r.json?.gates
  ;(r.status === 200 && gates?.exploratory?.min_abs_ic === 0.02
      && gates?.strict?.min_abs_t === 2.5 && r.json.max_auto_pool === 48)
    ? pass('config 三档门槛静态面')
    : fail('config 三档门槛静态面', `body=${JSON.stringify(r.json)?.slice(0, 160)}`)

  // ── run 发起（真 worker）
  r = await call(BACKEND, '/api/backtest/mining/runs', { method: 'POST', body: miningRequest() })
  const runId = r.json?.run_id
  ;(r.status === 200 && /^[0-9a-f]{32}$/.test(runId || '')
      && ['queued', 'running'].includes(r.json?.status))
    ? pass('run 发起（真 sidecar 链）', `run_id=${runId}`)
    : fail('run 发起', `status=${r.status} body=${r.text?.slice(0, 200)}`)
  if (!runId) return process.exit(1)

  // ── SSE 全事件流（queued→running→progress*→终态）
  const sse = await readSse(runId)
  const terminal = sse.events[sse.events.length - 1]
  ;(sse.events[0] === 'queued' && sse.events.includes('running')
      && sse.events.includes('progress') && terminal === 'succeeded')
    ? pass('SSE 事件流全链', `${sse.events.length} 事件，终态=${terminal}`)
    : fail('SSE 事件流全链', `events=${JSON.stringify(sse.events).slice(0, 200)}`)

  // ── Last-Event-ID 游标续传（终态游标后重连 → 只收终态补发，幂等收流）
  const replay = await readSse(runId, sse.lastId)
  ;(replay.events.length >= 1 && TERMINAL.has(replay.events[replay.events.length - 1]))
    ? pass('Last-Event-ID 游标续传（终态后重连幂等收流）', `events=${JSON.stringify(replay.events)}`)
    : fail('Last-Event-ID 游标续传', `events=${JSON.stringify(replay.events)}`)

  // ── 详情投影（_project_run 形状）
  r = await call(BACKEND, `/api/backtest/mining/runs/${runId}`)
  const detail = r.json
  ;(r.status === 200 && detail?.status === 'succeeded'
      && Array.isArray(detail?.request?.factor_names)
      && detail?.source === 'manual'
      && typeof detail?.summary?.candidate_count === 'number'
      && typeof detail?.summary?.peak_rss_bytes === 'number')
    ? pass('详情投影（request/source/summary compact/遥测）',
        `candidate_count=${detail.summary.candidate_count} peak_rss=${detail.summary.peak_rss_bytes}`)
    : fail('详情投影', `body=${r.text?.slice(0, 200)}`)

  // ── result 投影（_project_result 镜像 + gate 如实）
  r = await call(BACKEND, `/api/backtest/mining/runs/${runId}/result`)
  const result = r.json
  const cand = result?.candidates?.[0]
  ;(r.status === 200 && Array.isArray(result?.candidates) && result.candidates.length >= 1
      && typeof cand?.gate?.qualified === 'boolean' && Array.isArray(cand?.gate?.reasons)
      && result?.correlation?.labels?.length >= 1
      && Array.isArray(result?.regimes) && result?.telemetry?.peak_rss_bytes > 0)
    ? pass('result 投影（candidates+gate/correlation/regimes/telemetry）',
        `candidates=${result.candidates.length} qualified=${cand.gate.qualified}`)
    : fail('result 投影', `body=${r.text?.slice(0, 200)}`)
  const signature = cand?.signature

  // ── promote 幂等（两次同 id；status=promoted）
  const sigQ = encodeURIComponent(signature)
  r = await call(BACKEND, `/api/backtest/mining/runs/${runId}/candidates/${sigQ}/promote`, { method: 'POST', body: {} })
  const promoted1 = r.json
  r = await call(BACKEND, `/api/backtest/mining/runs/${runId}/candidates/${sigQ}/promote`, { method: 'POST', body: {} })
  const promoted2 = r.json
  ;(promoted1?.id && promoted1.id === promoted2?.id && promoted2?.status === 'promoted')
    ? pass('promote 幂等（V22 provenance 同 id 回读）', `id=${promoted1.id} status=${promoted2.status}`)
    : fail('promote 幂等', `b1=${JSON.stringify(promoted1)?.slice(0, 120)} b2=${JSON.stringify(promoted2)?.slice(0, 120)}`)

  // ── publish 达标门 409（exploratory 候选如实拒，reasons 随 detail）
  r = await call(BACKEND, `/api/backtest/mining/runs/${runId}/candidates/${sigQ}/publish`, { method: 'POST', body: {} })
  ;(r.status === 409 && r.json?.errCode === 'MINING-GATE' && r.json?.detail?.includes('门槛'))
    ? pass('publish 达标门 409（MINING-GATE + reasons）', String(r.json?.detail).slice(0, 120))
    : fail('publish 达标门 409', `status=${r.status} body=${r.text?.slice(0, 200)}`)

  // ── cancel 协作链（第二 run：变体 symbols 防 DUP）
  r = await call(BACKEND, '/api/backtest/mining/runs', {
    method: 'POST',
    body: { ...miningRequest(), symbols: SYMBOLS.slice(0, 12) },
  })
  const cancelRunId = r.json?.run_id
  let cancelOk = r.status === 200 && cancelRunId
  if (cancelOk) {
    const cres = await call(BACKEND, `/api/backtest/mining/runs/${cancelRunId}/cancel`, { method: 'POST', body: {} })
    cancelOk = cres.status === 200 && cres.json?.status === 'cancelling'
    const terminalRun = await awaitTerminal(cancelRunId, 120)
    cancelOk = cancelOk && terminalRun?.status === 'cancelled'
    const again = await call(BACKEND, `/api/backtest/mining/runs/${cancelRunId}/cancel`, { method: 'POST', body: {} })
    cancelOk = cancelOk && again.status === 400   // 终态再取消：RUN_STATE_INVALID（TSP MiningRunValidationError 400 同语义）
    const result422 = await call(BACKEND, `/api/backtest/mining/runs/${cancelRunId}/result`)
    cancelOk = cancelOk && result422.status === 422
  }
  cancelOk ? pass('cancel 协作链（cancelling→cancelled→再取消 400→result 422）')
           : fail('cancel 协作链', `run=${cancelRunId}`)

  // ── 隔离：miner 账号查 admin run → 404（不泄露存在性）
  await call(BACKEND, '/api/auth/register', {
    method: 'POST', useCookie: false,
    body: { username: 'miner', password: PASSWORD },
  })
  const adminCookie = sessionCookie
  sessionCookie = ''
  await call(BACKEND, '/api/auth/login', {
    method: 'POST', useCookie: false,
    body: { username: 'miner', password: PASSWORD },
  })
  const minerCookie = sessionCookie
  sessionCookie = minerCookie
  const cross = await call(BACKEND, `/api/backtest/mining/runs/${runId}`)
  sessionCookie = adminCookie
  cross.status === 404 ? pass('跨用户隔离 404（不泄露存在性）')
                       : fail('跨用户隔离 404', `status=${cross.status}`)

  // ── 汇总
  const passed = results.filter(Boolean).length
  console.log(`\n== E2E mining: ${passed}/${results.length} 通过 ==`)
  process.exit(passed === results.length ? 0 : 1)
}

main().catch((e) => {
  console.error('[FATAL]', e)
  process.exit(1)
})
