#!/usr/bin/env node
/**
 * E2E: M7 上游同步中心（票 M7-03，e2e-research.mjs cookie jar 模式同款）。
 *
 * 用法：BACKEND_BASE=http://127.0.0.1:8080 node scripts/dev/e2e-upstream.mjs
 *
 * 断言面（只读查询，无 LLM 依赖）：未登录 401 / 聚合契约形状（sources≥6、
 * state 三值集、traces 形态）/ POST refresh 可达 / degraded 双形态容忍
 * （degraded=true 亦 PASS 并显式标注）。
 */

const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'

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

async function call(path, { method = 'GET', body } = {}) {
  const headers = { 'Content-Type': 'application/json' }
  if (sessionCookie) headers['Cookie'] = sessionCookie
  const r = await fetch(`${BACKEND}${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    redirect: 'manual',
    signal: AbortSignal.timeout(120_000),   // 首查含 6 上游 ls-remote（有网 ~10s，离线走 5s 超时×6）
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
  console.log(`E2E upstream @ backend=${BACKEND}`)

  // ── 1. 未登录 401
  const anon = await call('/api/upstream/checkpoints')
  if (anon.status === 401) pass_('未登录 GET /checkpoints 401')
  else fail_('未登录 401', `got ${anon.status}`)
  const anonRefresh = await call('/api/upstream/refresh', { method: 'POST' })
  if (anonRefresh.status === 401) pass_('未登录 POST /refresh 401')
  else fail_('refresh 401', `got ${anonRefresh.status}`)

  // ── 2. 登录链
  const username = `e2e_upstream_${Date.now() % 100000}`
  const password = 'lightup-19-pass'
  await call('/api/auth/register', { method: 'POST', body: { username, password } })
  const login = await call('/api/auth/login', { method: 'POST', body: { username, password } })
  if (login.status === 200 && sessionCookie) pass_('登录链 register→login')
  else { fail_('登录链', `status=${login.status}`); return finish() }

  // ── 3. POST refresh 可达（强失效重建）
  const refreshed = await call('/api/upstream/refresh', { method: 'POST' })
  if (refreshed.status === 200) pass_('POST /refresh 200')
  else { fail_('refresh', `got ${refreshed.status}`); return finish() }

  // ── 4. 聚合契约形状（refresh 后的响应即是现算面）
  const body = refreshed.json
  const sources = Array.isArray(body?.sources) ? body.sources : null
  if (!sources) { fail_('契约形状', 'sources 非数组'); return finish() }

  if (body.degraded === true) {
    // 降级形态（docs/upstream 缺失或全离线）：非 LLM 断言照常 PASS + 显式标注
    console.log('[INFO] degraded=true —', body.note || '')
    pass_('degraded 面容忍（200 + note，不 5xx）', `sources=${sources.length}`)
  } else {
    pass_('非降级面 degraded=false', `sources=${sources.length}`)
  }

  if (body.generated_at && typeof body.generated_at === 'string')
    pass_('generated_at 随行')
  else fail_('generated_at')

  if (body.degraded !== true) {
    if (sources.length >= 6) pass_('6 上游全量出卡', `sources=${sources.length}`)
    else fail_('上游数量', `got ${sources.length}（期望 ≥6）`)
    const badState = sources.filter((s) => !['synced', 'behind', 'unknown'].includes(s.state))
    if (badState.length === 0) pass_('state 三值集（synced/behind/unknown）')
    else fail_('state 值域', JSON.stringify(badState.map((s) => [s.name, s.state])))
    const missing = sources.filter((s) => !s.name || !s.repo || !s.pinned)
    if (missing.length === 0) pass_('每卡必有 name/repo/pinned')
    else fail_('必填键', JSON.stringify(missing.map((s) => s.name)))
    const tsp = sources.find((s) => s.name === 'tick-stock-panel')
    if (tsp && typeof tsp.behind_count !== 'undefined')
      pass_('Tier B behind_count 随行（tick-stock-panel）',
        `behind_count=${JSON.stringify(tsp.behind_count)}`)
    else fail_('behind_count', 'tick-stock-panel 卡缺 behind_count 键')
    const agentscope = sources.find((s) => s.name === 'agentscope-java')
    if (agentscope && typeof agentscope.latest_tag !== 'undefined')
      pass_('latest_tag 随行（agentscope-java）', `latest_tag=${JSON.stringify(agentscope.latest_tag)}`)
    else fail_('latest_tag', '缺 latest_tag 键')
    const traceBad = (body.traces || []).filter(
      (t) => !t.java_class || !('baseline' in t) || !t.status,
    )
    if (Array.isArray(body.traces) && traceBad.length === 0)
      pass_('port-trace 静态面形态', `traces=${body.traces.length}`)
    else fail_('traces 形态', `bad=${traceBad.length}`)
  } else {
    skipSources()
  }

  return finish()
}

function skipSources() {
  console.log('[SKIP] 降级面跳过 sources 逐项断言（docs/upstream 缺失或离线）')
}

function finish() {
  console.log('————————————————————————————————————————————————————————————')
  const ok = fail.length === 0
  console.log(
    `E2E upstream: PASS ${pass}` +
      (fail.length ? ` + FAIL ${fail.length}（${fail.join('; ')}）` : '') +
      ` → EXIT ${ok ? 0 : 1}`,
  )
  process.exit(ok ? 0 : 1)
}

main().catch((e) => {
  console.error('[FATAL]', e)
  process.exit(1)
})
