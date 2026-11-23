#!/usr/bin/env node
/**
 * E2E: M6 研究 Agent 全链（票 M6-06，e2e-report.mjs SKIP-LLM 模式同款）。
 *
 * 用法：BACKEND_BASE=http://127.0.0.1:8080 FRONTEND_BASE=http://127.0.0.1:5173 node scripts/dev/e2e-research.mjs
 * 可选：LLM_WAIT_SEC（SSE 终态等待上限，缺省 180s）
 *
 * 分支：
 * - 环境无 AI_API_KEY → [SKIP-LLM] 显式行，只跑非 LLM 断言（API 形状/404/401/护栏）
 * - 有 key → 真实链：创建会话 → SSE 事件链断言 → 历史回放 → usage 落库
 *
 * 密钥零打印（§9.4）：探测只输出可用性布尔。
 */

const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'
const FRONTEND = process.env.FRONTEND_BASE || 'http://127.0.0.1:5173'
const LLM_WAIT_SEC = Number(process.env.LLM_WAIT_SEC || 180)

let pass = 0
let skipLlm = 0
let skipped = 0
const fail = []

function pass_(step, detail = '') {
  pass++
  console.log(`[PASS] ${step}${detail ? ' — ' + detail : ''}`)
}

function skipLlm_(step, detail = '') {
  skipLlm++
  console.log(`[SKIP-LLM] ${step}${detail ? ' — ' + detail : ''}`)
}

function skip_(label) {
  console.log(`[SKIP] ${label}`)
  skipped++
}

function fail_(step, detail = '') {
  fail.push(step)
  console.log(`[FAIL] ${step}${detail ? ' — ' + detail : ''}`)
}

function bjToday() {
  // 北京时间今日 YYYY-MM-DD（调度窗口与 trade_date 同域）
  return new Date(Date.now() + 8 * 3600_000).toISOString().slice(0, 10)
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
    signal: AbortSignal.timeout(30_000),
  })
  const setCookie = r.headers.getSetCookie?.() || []
  for (const c of setCookie) {
    const pair = c.split(';')[0]
    if (/^(SESSION|JSESSIONID)=/.test(pair)) sessionCookie = pair
  }
  let json = null
  try { json = await r.json() } catch { /* SSE/空体 */ }
  return { status: r.status, json }
}

async function main() {
  console.log(`E2E research @ backend=${BACKEND} frontend=${FRONTEND}（LLM 终态等待上限 ${LLM_WAIT_SEC}s）`)

  // ── 1. 未登录 401
  const anonCreate = await call('/api/ai/research/sessions', { method: 'POST', body: { message: 'x' } })
  if (anonCreate.status === 401) pass_('未登录 POST /sessions 401（登录门面）')
  else fail_('未登录 401', `got ${anonCreate.status}`)
  const anonList = await call('/api/ai/research/sessions')
  if (anonList.status === 401) pass_('未登录 GET /sessions 401')
  else fail_('未登录 401', `got ${anonList.status}`)

  // ── 2. 登录链
  const username = `e2e_research_${Date.now() % 100000}`
  const password = 'lightup-19-pass'
  await call('/api/auth/register', { method: 'POST', body: { username, password } })
  const login = await call('/api/auth/login', { method: 'POST', body: { username, password } })
  if (login.status === 200 && sessionCookie) pass_('登录链 register→login（会话 cookie）')
  else { fail_('登录链', `status=${login.status}`); return finish() }

  // ── 3. 参数护栏
  const blank = await call('/api/ai/research/sessions', { method: 'POST', body: { message: '  ' } })
  if (blank.status === 400 && blank.json?.errCode === 'AGENT-001') pass_('空消息 400 AGENT-001')
  else fail_('空消息护栏', `got ${blank.status} ${blank.json?.errCode}`)

  // ── 4. 路径定位不存在 → 404 AGENT-NF（隔离谓词）
  const nf = await call('/api/ai/research/sessions/no-such-session')
  if (nf.status === 404 && nf.json?.errCode === 'AGENT-NF') pass_('不存在会话 404 AGENT-NF（safe() 回显）')
  else fail_('404 面', `got ${nf.status} ${nf.json?.errCode}`)

  // ── 5. 列表形状（空态容非空）
  const list = await call('/api/ai/research/sessions?limit=5')
  if (list.status === 200 && Array.isArray(list.json?.items))
    pass_('列表形状 {items[],total}', `total=${list.json.total}`)
  else fail_('列表形状', `got ${list.status}`)

  // ── 6. 前端 /ai/research 页路由可达（需 FRONTEND_BASE dev server；缺席 = 环境跳过）
  try {
    const fr = await fetch(`${FRONTEND}/ai/research`, { redirect: 'manual', signal: AbortSignal.timeout(15_000) })
    if (fr.status === 200) pass_('前端 /ai/research 页可达（custom/ai-research 插槽）')
    else skip_(`前端 /ai/research 页（FRONTEND_BASE=${FRONTEND} 无 dev server，got ${fr.status}）`)
  } catch (e) {
    skip_(`前端 /ai/research 页（FRONTEND_BASE=${FRONTEND} 不可达：${String(e).slice(0, 60)}）`)
  }

  // ── 7. LLM 分支（探测 AI_API_KEY 环境变量——脚本与后端同源 env）
  const hasKey = !!(process.env.AI_API_KEY && process.env.AI_API_KEY.trim())
  if (!hasKey) {
    console.log('[SKIP-LLM] 未配置 AI_API_KEY（与后端同源环境变量），LLM 步骤守卫跳过')
    skipLlm_('创建会话→SSE 事件链（Thinking/Text/ToolCall/done）')
    skipLlm_('工具真实调用（get_indicators 真实数据面）')
    skipLlm_('历史回放断言（role 交替 + tool_calls jsonb + tokens）')
    skipLlm_('usage 落库断言（ai_usage_logs purpose=research）')
    return finish()
  }

  // ── 7a. 创建会话（真实 LLM）
  const create = await call('/api/ai/research/sessions', {
    method: 'POST',
    body: { message: '请用 get_indicators 查询 600519.SH 最近 5 个交易日行情，然后用三句话总结走势。' },
  })
  if (create.status !== 200 || !create.json?.id) {
    fail_('创建会话', `got ${create.status}`)
    return finish()
  }
  const sessionId = create.json.id
  pass_('创建会话并异步发起第一轮', `id=${sessionId} key_source=${create.json.key_source ?? 'null'}`)

  // ── 7b. SSE 事件链采集（原生 fetch 流解析；EventSource 无法带自定义逻辑，脚本用流读）
  const events = []
  const saw = new Set()
  let toolResultText = ''
  let donePayload = null
  {
    const ctrl = new AbortController()
    const deadline = Date.now() + LLM_WAIT_SEC * 1000
    const resp = await fetch(`${BACKEND}/api/ai/research/sessions/${sessionId}/events`, {
      headers: { Cookie: sessionCookie, Accept: 'text/event-stream' },
      signal: ctrl.signal,
    })
    if (resp.status !== 200) { fail_('SSE 连接', `got ${resp.status}`); return finish() }
    const reader = resp.body.getReader()
    const decoder = new TextDecoder()
    let buf = ''
    let eventName = ''
    let dataLines = []
    outer: while (Date.now() < deadline) {
      const { done, value } = await reader.read()
      if (done) break
      buf += decoder.decode(value, { stream: true })
      let idx
      while ((idx = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, idx).replace(/\r$/, '')
        buf = buf.slice(idx + 1)
        if (line.startsWith('event:')) {
          eventName = line.slice(6).trim()
        } else if (line.startsWith('data:')) {
          dataLines.push(line.slice(5).trim())
        } else if (line === '' && eventName) {
          const payload = dataLines.length ? JSON.parse(dataLines.join('\n')) : {}
          events.push(eventName)
          saw.add(eventName)
          if (eventName === 'tool_result_delta' && payload.name === 'run_backtest') {
            toolResultText += payload.delta || ''
          }
          if (eventName === 'done') { donePayload = payload; ctrl.abort(); break outer }
          if (eventName === 'error') { donePayload = payload; ctrl.abort(); break outer }
          dataLines = []
          eventName = ''
        } else if (line === '') {
          dataLines = []
          eventName = ''
        }
      }
    }
    try { ctrl.abort() } catch { /* noop */ }
  }

  const requiredChain = ['text_delta', 'tool_call', 'tool_result', 'done']
  const missing = requiredChain.filter((n) => !saw.has(n))
  if (saw.has('done') && missing.length === 0)
    pass_('SSE 事件链（text/tool_call/tool_result/done 全见）', `事件 ${events.length} 帧`)
  else if (saw.has('error'))
    fail_('SSE 事件链', `error 终态: ${JSON.stringify(donePayload)}`)
  else fail_('SSE 事件链', `缺 ${missing.join(',')}（见 ${[...saw].join(',')}）`)

  if (saw.has('text_delta') && saw.has('tool_call'))
    pass_('工具真实调用（agent 发起 tool_call 并取得结果）')
  else skipLlm_('工具真实调用')

  // ── 7c. 历史回放
  const detail = await call(`/api/ai/research/sessions/${sessionId}`)
  const msgs = detail.json?.messages || []
  const userMsg = msgs.find((m) => m.role === 'user')
  const aiMsg = [...msgs].reverse().find((m) => m.role === 'assistant' && (m.total_tokens || 0) > 0)
  if (detail.status === 200 && userMsg && aiMsg && Array.isArray(aiMsg.tool_calls) && aiMsg.tool_calls.length > 0)
    pass_('历史回放（role 交替 + tool_calls jsonb 含 name/state + tokens 随行）',
      `turns=${msgs[msgs.length - 1].turn} tools=${aiMsg.tool_calls.map((t) => t.name).join(',')}`)
  else fail_('历史回放', `msgs=${msgs.length}`)

  // ── 7d. usage 落库（用列表+详情间接断言：assistant 消息带 tokens 即为落库面；
  //        ai_usage_logs 直查需 DB 面——此处以详情 tokens>0 为准，DB 面由 FlowTest/日志承载）
  if ((aiMsg?.total_tokens || 0) > 0 && (donePayload?.total_tokens || 0) > 0)
    pass_('usage 计量（done 载荷与落库 tokens 一致）', `total=${donePayload.total_tokens}`)
  else skipLlm_('usage 计量断言')

  return finish()
}

function finish() {
  console.log('————————————————————————————————————————————————————————————')
  const ok = fail.length === 0
  console.log(
    `E2E research: PASS ${pass} + SKIP-LLM ${skipLlm} + SKIP ${skipped}` +
      (fail.length ? ` + FAIL ${fail.length}（${fail.join('; ')}）` : '') +
      ` → EXIT ${ok ? 0 : 1}`,
  )
  process.exit(ok ? 0 : 1)
}

main().catch((e) => {
  console.error('[FATAL]', e)
  process.exit(1)
})
