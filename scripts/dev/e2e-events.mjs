#!/usr/bin/env node
/**
 * E2E: M8 事件日历 + AI 影响（票 M8-05，cookie jar 模式）。
 * 用法：BACKEND_BASE=http://127.0.0.1:8080 node scripts/dev/e2e-events.mjs
 * 分支：AI_API_KEY 在位 → analyze 端到端结构化断言 + 五元组 + 幂等复用；
 *       缺失 → analyze 步骤 SKIP-LLM。
 */

const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'

let pass = 0
let skipLlm = 0
const fail = []

function pass_(step, detail = '') {
  pass++
  console.log(`[PASS] ${step}${detail ? ' — ' + detail : ''}`)
}
function fail_(step, detail = '') {
  fail.push(step)
  console.log(`[FAIL] ${step}${detail ? ' — ' + detail : ''}`)
}
function skipLlm_(step, detail = '') {
  skipLlm++
  console.log(`[SKIP-LLM] ${step}${detail ? ' — ' + detail : ''}`)
}

let sessionCookie = null

async function call(path, { method = 'GET', body, timeoutMs = 30_000 } = {}) {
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
  console.log(`E2E events @ backend=${BACKEND}`)

  // ── 1. 认证面（翻面注：/api/events/calendar 已入匿名 GET 白名单公开降级面
  //     ——Guest 口径同 GuestPublicAccessFlowTest；写面仍认证 401）
  if ((await call('/api/events/calendar')).status === 200)
    pass_('未登录日历 200（公开降级面）')
  else fail_('未登录日历 200（公开降级面）')
  if ((await call('/api/events', { method: 'POST', body: { title: 'x', date: '2026-09-17' } })).status === 401)
    pass_('未登录录入 401')
  else fail_('未登录录入 401')

  // ── 2. 登录（POST /api/events 需 ADMIN 角色）
  //
  // M103：原写法用 E2E_PASSWORD 默认值登 admin——真实部署的 admin 密码不是
  // 默认值，恒 401 后整条链断掉（连不需要 ADMIN 的日历/风向标面也测不到）。
  // 改为：admin 密码走 E2E_ADMIN_PASSWORD；缺失则「只跑免 ADMIN 面 + 录入面 SKIP」。
  // 这样在不知道 admin 密码的环境里，日历契约仍被验收，而录入面如实标注未验。
  const password = process.env.E2E_ADMIN_PASSWORD || ''
  let adminOk = false
  if (password) {
    await call('/api/auth/login', { method: 'POST', body: { username: 'admin', password } })
    adminOk = !!sessionCookie
  }
  if (adminOk) pass_('登录链（admin=ADMIN）')
  else console.log('[SKIP] 未提供 E2E_ADMIN_PASSWORD 或 admin 登录失败——ADMIN 录入面跳过（日历面照测）')

  // ── 3. 日历契约（窗口规则真实生成）
  const calendar = await call('/api/events/calendar?start=2026-08-01&end=2026-11-30')
  if (calendar.status !== 200) { fail_('日历', `got ${calendar.status}`); return finish() }
  const events = calendar.json?.events || []
  const hasQ3 = events.some((e) => e.id === 'ew-2026-10' && e.kind === 'earnings_window')
  if (hasQ3) pass_('窗口规则真实生成（ew-2026-10 三季报窗口在列）', `events=${events.length}`)
  else fail_('窗口规则', JSON.stringify(events.map((e) => e.id)))
  const bench = calendar.json?.benchmark_today || {}
  if ('available' in bench && 'note' in bench)
    pass_('风向标面如实（available+note 双键）', `available=${bench.available}`)
  else fail_('风向标面', JSON.stringify(bench))

  // ── 4. 手工录入 → 日历可见 → 详情（需 ADMIN；无 admin 会话则整段 SKIP）
  if (!adminOk) {
    console.log('[SKIP] 手工录入 / 日历可见（需 ADMIN 会话——设 E2E_ADMIN_PASSWORD 后重跑）')
  } else {
    const created = await call('/api/events', {
      method: 'POST',
      body: { title: '美联储议息会议（e2e 示例录入，以官方公布为准）', date: '2026-09-17', scope: '美联储', note: 'e2e 探针用后即删不删亦无碍' },
    })
    if (created.status !== 200 || !created.json?.id?.startsWith('manual-')) {
      fail_('手工录入', `got ${created.status}`)
    } else {
      const manualId = created.json.id
      pass_('手工录入（ADMIN）', `id=${manualId}`)
      const inCalendar = await call('/api/events/calendar?start=2026-09-01&end=2026-09-30')
      if ((inCalendar.json?.events || []).some((e) => e.id === manualId))
        pass_('手工事件出现在日历')
      else fail_('手工事件可见')
    }
  }

  // ── 5. 个股级预约披露（东财，票 01b）
  const earnings = await call('/api/events/earnings?date=2026-07-16', { timeoutMs: 60_000 })
  if (earnings.status === 200 && earnings.json?.degraded === false) {
    const items = earnings.json.items || []
    if (items.length > 0 && items[0].symbol && 'is_published' in items[0])
      pass_('个股级预约披露（东财真实数据）', `items=${items.length} 样例=${items[0].symbol}`)
    else fail_('预约披露 items', JSON.stringify(items).slice(0, 80))
  } else if (earnings.status === 200 && earnings.json?.degraded === true) {
    console.log('[INFO] 预约披露降级（上游不可达）—', earnings.json.note || '')
    pass_('预约披露降级面容忍（200 + degraded）')
  } else fail_('预约披露', `got ${earnings.status}`)

  // ── 6. LLM 分支：analyze 端到端
  const hasKey = !!(process.env.AI_API_KEY && process.env.AI_API_KEY.trim())
  if (!hasKey) {
    console.log('[SKIP-LLM] 未配置 AI_API_KEY，analyze 步骤守卫跳过')
    skipLlm_('analyze 端到端（结构化 verdict + 五元组 + 幂等复用）')
    return finish()
  }
  const analyze = await call(`/api/events/${manualId}/analyze`, { method: 'POST', timeoutMs: 240_000 })
  if (analyze.status === 400 && analyze.json?.errCode === 'EVT-LLM') {
    skipLlm_('analyze', '后端侧 LLM 生成失败（余额/上游）—按守卫跳过')
    return finish()
  }
  if (analyze.status !== 200) { fail_('analyze', `got ${analyze.status}`); return finish() }
  const verdict = analyze.json?.analysis?.verdict || {}
  const provenance = analyze.json?.analysis?.provenance || {}
  if (['利好', '利空', '中性'].includes(verdict.direction) && verdict.logic_chain)
    pass_('AI 影响分析结构化（direction+logic_chain）', `direction=${verdict.direction} intensity=${verdict.intensity}`)
  else fail_('AI 影响分析 verdict', JSON.stringify(verdict).slice(0, 100))
  if (['data_coverage', 'confidence', 'generated_at', 'model', 'risk_notice'].every((k) => k in provenance))
    pass_('披露五元组（provenance 五键齐）', `confidence=${provenance.confidence}`)
  else fail_('五元组', JSON.stringify(provenance).slice(0, 80))
  const again = await call(`/api/events/${manualId}/analyze`, { method: 'POST', timeoutMs: 60_000 })
  if (again.status === 200 && again.json?.reused === true)
    pass_('幂等复用（复跑 reused=true 零重复 LLM）')
  else fail_('幂等复用', JSON.stringify(again.json).slice(0, 80))

  return finish()
}

function finish() {
  console.log('————————————————————————————————————————————————————————————')
  const ok = fail.length === 0
  console.log(
    `E2E events: PASS ${pass} + SKIP-LLM ${skipLlm}` +
      (fail.length ? ` + FAIL ${fail.length}（${fail.join('; ')}）` : '') +
      ` → EXIT ${ok ? 0 : 1}`,
  )
  process.exit(ok ? 0 : 1)
}

main().catch((e) => {
  console.error('[FATAL]', e)
  process.exit(1)
})
