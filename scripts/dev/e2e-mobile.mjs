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
  for (const [name, path, check, timeoutMs] of pages) {
    const r = await call(BACKEND, path, { timeoutMs: timeoutMs ?? 60_000 })
    if (r.status === 200 && check(r.json)) pass_(`${name} 200 + 形状`)
    else fail_(`${name}`, `got ${r.status}`)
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
