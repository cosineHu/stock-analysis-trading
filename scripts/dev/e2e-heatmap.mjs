#!/usr/bin/env node
/**
 * E2E: M8 板块热力图（票 M8-05）。用法：BACKEND_BASE=... node scripts/dev/e2e-heatmap.mjs
 * fuyao key 在位 → 真数据断言（sectors 非空 + 温度数值）；缺失/上游失败 →
 * degraded 面容忍 PASS + 显式标注。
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

async function call(path, { method = 'GET', body, timeoutMs = 60_000 } = {}) {
  const headers = { 'Content-Type': 'application/json' }
  if (sessionCookie) headers['Cookie'] = sessionCookie
  const r = await fetch(`${BACKEND}${path}`, {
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
  console.log(`E2E heatmap @ backend=${BACKEND}`)

  // 翻面（本仓偏差记录）：/api/heatmap/sectors 已入匿名 GET 白名单（公开降级面，
  // GuestPublicAccessFlowTest 同口径）——未登录 200 空态而非 401
  if ((await call('/api/heatmap/sectors?tag=industry')).status === 200)
    pass_('未登录公开面 200（降级空态）')
  else fail_('未登录公开面 200（降级空态）')

  // M60：固定 e2e 账号 + register-ignore（e2e-mobile 惯例）——原唯一用户名
  // （Date.now()%100000）每跑一次泄漏一个孤儿账号进库（本轮清理 3 个残留）。
  const username = 'e2e_heatmap'
  const reg = await call('/api/auth/register', { method: 'POST', body: { username, password: 'secret123' } })
  const login = await call('/api/auth/login', { method: 'POST', body: { username, password: 'secret123' } })
  if (login.status === 200 && sessionCookie) pass_('登录链', `register=${reg.status}`)
  else { fail_('登录链', `register=${reg.status} login=${login.status}`); return finish() }

  const badTag = await call('/api/heatmap/sectors?tag=nope')
  if (badTag.status === 400) pass_('非法 tag 400（HEAT-001）')
  else fail_('非法 tag', `got ${badTag.status}`)

  for (const tag of ['industry', 'concept']) {
    const resp = await call(`/api/heatmap/sectors?tag=${tag}`, { timeoutMs: 120_000 })
    if (resp.status !== 200) { fail_(`tag=${tag}`, `got ${resp.status}`); continue }
    const body = resp.json || {}
    const sectors = Array.isArray(body.sectors) ? body.sectors : []
    if (body.degraded === true) {
      console.log(`[INFO] tag=${tag} degraded —`, body.note || '')
      pass_(`tag=${tag} 降级面容忍（200 + 空 sectors + note）`)
    } else {
      const numeric = sectors.filter((s) => typeof s.temp === 'number' && s.name)
      if (sectors.length > 0 && numeric.length === sectors.length)
        pass_(`tag=${tag} 真数据 treemap 面`, `sectors=${sectors.length} 样例=${sectors[0].name} temp=${sectors[0].temp?.toFixed?.(2)}`)
      else fail_(`tag=${tag} 数据面`, `sectors=${sectors.length}`)
    }
  }

  return finish()
}

function finish() {
  console.log('————————————————————————————————————————————————————————————')
  const ok = fail.length === 0
  console.log(
    `E2E heatmap: PASS ${pass}` +
      (fail.length ? ` + FAIL ${fail.length}（${fail.join('; ')}）` : '') +
      ` → EXIT ${ok ? 0 : 1}`,
  )
  process.exit(ok ? 0 : 1)
}

main().catch((e) => {
  console.error('[FATAL]', e)
  process.exit(1)
})
