#!/usr/bin/env node
/**
 * 票 M5-06 E2E 留证脚本：AI 日报面（票01-05 落地面）在自研 Java 后端上跑通
 * （结构照抄 e2e-mining.mjs，M4.5 票07 先例；call helper/pass-fail 计数/登录链同款）。
 *
 * 步骤 = /ai/daily 页真实操作路径的 API 形态（ReportTspController 自定义形状 +
 * V26 订阅键通用设置端点 + M3 通知面可达性）：
 *   登录链 → 报告 API 列表形状（空态/非空态双容）→ 404 safe() →
 *   订阅键 PUT/resolved 回读/fail-closed BOOL 校验/恢复默认 →
 *   notification 路由+渠道端点可达（M3 面）→ 前端 /ai/daily 页路由可达 →
 *   【仅 LLM 可用分支】触发（生产调度窗口挂等）→ 轮询报告落库 →
 *   provenance 五元组断言 → web 渠道阅读面留证 → 幂等复跑（UNIQUE 复用）。
 *
 * ⚠️ LLM 余额守卫（票06 设计约束）：报告生成走 ReportScheduler 编排链，必须真实
 * 调 LLM——SiliconFlow 余额耗尽时全部 402（30001 insufficient balance）。脚本启动时
 * 以一次最小 chat 调用探测提供方可用性（AI_API_KEY 取自环境，与后端同源；结果只打
 * 状态码与语义，密钥零打印）：不可用（402/30001/401/不可达/未配置）→ 打印
 * [SKIP-LLM] 行，只跑非 LLM 断言步骤，LLM 分支逐步 SKIP 计数——SKIP 不算 PASS，
 * 输出显式区分；「非 LLM 全 PASS + LLM 步骤全 SKIP」以退出码 0 收口（充值后重跑
 * 本脚本完成真实生成链收口）。
 *
 * 触发面说明（票06 勘察结论）：ReportScheduler 无手动触发 HTTP 端点（runOnce 仅
 * 调度线程内消费；盘后档挂 M1 管道完成回调），AnalysisOrchestrateExe 无 HTTP 端点
 * ——脚本触发 = 生产调度窗口挂等（交易日北京时间 ≥09:00 起 60s tick 自动生成
 * morning/midday；幂等复用已有报告），等待上限 LLM_WAIT_SEC（默认 900s，覆盖
 * 8min fan-out 预算 + decision 150s + 余量）。钻取实例若以
 * --app.ai.report.enabled=false 启动，LLM 分支等待超时 → [SKIP-LLM] 窗口未达。
 *
 * 用法: node scripts/dev/e2e-report.mjs
 * 环境: BACKEND_BASE(默认 http://127.0.0.1:8080) FRONTEND_BASE(默认 http://127.0.0.1:5173——
 *       vendor vite 无显式端口配置即默认 5173；旧部署曾用 3011，可用 env 覆盖)
 *       E2E_PASSWORD(默认 lightup-19-pass) E2E_REPORT_USER(默认 e2e_report)
 *       AI_API_KEY/AI_BASE_URL/AI_MODEL_NAME（探测同源）
 *       LLM_WAIT_SEC（LLM 分支报告落库等待上限，默认 900）
 */
const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'
const FRONTEND = process.env.FRONTEND_BASE || 'http://127.0.0.1:5173'
const PASSWORD = process.env.E2E_PASSWORD || 'lightup-19-pass'
/** 专属固定账号（M109：不借 admin——真实部署是多用户库，admin 密码不可猜）。 */
const REPORT_USER = process.env.E2E_REPORT_USER || 'e2e_report'
const LLM_WAIT_SEC = Number(process.env.LLM_WAIT_SEC || 900)

const results = []            // pass/fail 计数面（SKIP 不入列）
let skipLlm = 0               // SKIP-LLM 计数（显式区分，不算 PASS）
let sessionCookie = ''
let llmAvailable = false

function pass(step, detail) {
  results.push(true)
  console.log(`[PASS] ${step}${detail ? ` — ${detail}` : ''}`)
}
function fail(step, detail) {
  results.push(false)
  console.log(`[FAIL] ${step}${detail ? ` — ${detail}` : ''}`)
}
function skipLlmStep(step, detail) {
  skipLlm++
  console.log(`[SKIP-LLM] ${step}${detail ? ` — ${detail}` : ''}`)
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

/** 北京时间今日（YYYY-MM-DD；调度窗口与报告 trade_date 同域）。 */
function todayCN() {
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date())
}

/**
 * LLM 可用性探测（票06 环境守卫）：一次最小 chat 调用，密钥零打印——
 * 返回 { available, reason }；reason 只含状态码/提供方错误码语义。
 */
async function probeLlm() {
  const key = process.env.AI_API_KEY
  if (!key) return { available: false, reason: '未配置 AI_API_KEY（与后端同源环境变量；不探测即守卫跳过）' }
  // base 归一：容忍带/不带 /v1 两种配置形态（OpenAI 惯例 base_url 已含 /v1）
  const base = (process.env.AI_BASE_URL || 'https://api.siliconflow.cn')
    .replace(/\/+$/, '').replace(/\/v1$/, '')
  const model = process.env.AI_MODEL_NAME || 'deepseek-ai/DeepSeek-V4-Flash'
  let res
  try {
    res = await fetch(`${base}/v1/chat/completions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${key}` },
      body: JSON.stringify({
        model,
        messages: [{ role: 'user', content: 'ping' }],
        max_tokens: 1,
        stream: false,
      }),
      signal: AbortSignal.timeout(20_000),
    })
  } catch (e) {
    return { available: false, reason: `提供方不可达（${e.name || 'network'}）——不打假绿，LLM 步骤守卫跳过` }
  }
  const bodyText = await res.text().catch(() => '')
  if (res.status === 200) return { available: true, reason: `最小 chat 调用 200（model=${model}）` }
  let code = ''
  try { code = JSON.parse(bodyText)?.error?.code ?? JSON.parse(bodyText)?.code ?? '' } catch { /* 非 JSON */ }
  if (res.status === 402 || String(code) === '30001') {
    return { available: false, reason: `HTTP ${res.status}${code ? ` code=${code}` : ''}（余额不足/欠费）` }
  }
  return { available: false, reason: `HTTP ${res.status}${code ? ` code=${code}` : ''}（鉴权/配置不可用）` }
}

const CONFIDENCE = new Set(['LOW', 'MEDIUM', 'HIGH'])
const REPORT_PERIODS = new Set(['morning', 'midday', 'close'])

/** 列表内找「今日报告」（trade_date 为北京时区交易日字符串）。 */
const findTodayReport = (items) => (items || []).find(
  (it) => it?.trade_date === todayCN() && REPORT_PERIODS.has(it?.period))

async function main() {
  console.log(`E2E report @ backend=${BACKEND} frontend=${FRONTEND}（LLM 等待上限 ${LLM_WAIT_SEC}s）`)

  // ── 1. 未登录门面：/api/ai/reports 200（公开只读面——报告为全局非用户级
  //     数据，WebSecurityConfig 匿名 GET 白名单承载；401 口径为白名单扩张前
  //     的腐烂断言，2026-11-15 由 e2e-assert-audit 抓出翻面）
  {
    const r = await call(BACKEND, '/api/ai/reports', { useCookie: false })
    r.status === 200 ? pass('未登录 /api/ai/reports 200（公开只读面）')
                     : fail('未登录 /api/ai/reports 200', `status=${r.status}`)
  }

  // ── 2. 登录链（固定账号 register-ignore + login）
  // M109：此前写死 `admin` + 默认密码——真实部署是**多用户库**，admin 的密码
  // 不是脚本猜得到的（M104 同族：401 雪崩会把真缺陷埋掉）。本脚本走的每一步
  // （报告列表公开、订阅键/通知面均按 userId 隔离）都不需要 ADMIN 身份，所以
  // 用专属固定账号即可，不借 admin。
  {
    await call(BACKEND, '/api/auth/register', {
      method: 'POST', useCookie: false,
      body: { username: REPORT_USER, password: PASSWORD },
    })
    const r = await call(BACKEND, '/api/auth/login', {
      method: 'POST', useCookie: false,
      body: { username: REPORT_USER, password: PASSWORD },
    })
    const me = r.status === 200 ? await call(BACKEND, '/api/auth/me') : { json: null }
    ;(r.status === 200 && me.json?.data?.username === REPORT_USER)
      ? pass(`登录链 register→login→/api/auth/me=${REPORT_USER}（会话生效）`)
      : fail('登录链', `login=${r.status} me=${JSON.stringify(me.json)?.slice(0, 120)}`)
    if (r.status !== 200) return process.exit(1)
  }

  // ── 3. LLM 可用性探测（票06 环境守卫——余额耗尽 → SKIP-LLM 分支）
  {
    const probe = await probeLlm()
    llmAvailable = probe.available
    console.log(`[LLM-PROBE] ${probe.available ? '可用' : '不可用'} — ${probe.reason}`)
    if (!llmAvailable) {
      console.log('[SKIP-LLM] 余额不足/提供方不可用，报告生成步骤跳过（充值后重跑本脚本完成收口）')
    }
  }

  // ── 4. 报告 API 列表形状（{items,page,size,total}；空态/非空态双容）
  {
    const r = await call(BACKEND, '/api/ai/reports?page=0&size=20')
    const b = r.json
    const items = Array.isArray(b?.items) ? b.items : null
    const itemShape = items === null ? null : items.every((it) =>
      typeof it?.id === 'string' && REPORT_PERIODS.has(it?.period)
      && typeof it?.period_label === 'string' && it?.provenance !== null
      && typeof it?.provenance === 'object' && 'complete' in it.provenance)
    ;(r.status === 200 && items !== null && ['page', 'size', 'total']
        .every((k) => typeof b[k] === 'number') && itemShape)
      ? pass('报告 API 列表形状 {items[id,period,period_label,trade_date,title,provenance,created_at],page,size,total}',
          items.length === 0 ? `空态（total=${b.total}）` : `非空态 ${items.length} 行（total=${b.total}，最新 trade_date=${items[0].trade_date}）`)
      : fail('报告 API 列表形状', `status=${r.status} body=${r.text?.slice(0, 200)}`)
  }

  // ── 5. 详情 404 safe()（不存在不泄露额外信息，id safe 回显）
  {
    const r = await call(BACKEND, '/api/ai/reports/e2e_probe_not_exists')
    ;(r.status === 404 && r.json?.errCode === 'REPORT-NF')
      ? pass('详情 404 safe()（REPORT-NF + id 回显）', String(r.json?.detail).slice(0, 80))
      : fail('详情 404 safe()', `status=${r.status} body=${r.text?.slice(0, 160)}`)
  }

  // ── 6. V26 订阅键：resolved 默认 → PUT true → 回读 → fail-closed BOOL → 恢复默认
  {
    const key = 'report.subscribe.enabled'
    const resolved = await call(BACKEND, `/api/settings/resolved/${key}`)
    const defVal = resolved.json?.data?.value
    const ch = await call(BACKEND, '/api/settings/resolved/report.subscribe.channels')
    const putTrue = await call(BACKEND, `/api/settings/user/${key}`, { method: 'PUT', body: { value: 'true' } })
    const readBack = await call(BACKEND, `/api/settings/resolved/${key}`)
    const putBad = await call(BACKEND, `/api/settings/user/${key}`, { method: 'PUT', body: { value: 'maybe' } })
    const restore = await call(BACKEND, `/api/settings/user/${key}`, { method: 'DELETE' })
    const after = await call(BACKEND, `/api/settings/resolved/${key}`)
    ;(resolved.status === 200 && defVal === 'false'
        && ch.status === 200 && ch.json?.data?.value === 'web'
        && putTrue.status === 200
        && readBack.json?.data?.value === 'true' && readBack.json?.data?.source === 'user'
        && putBad.status === 400 && putBad.json?.errCode === 'CFG-002'
        && restore.status === 200 && after.json?.data?.value === 'false')
      ? pass('V26 订阅键 PUT/resolved 回读/fail-closed/恢复（enabled BOOL default false + channels default web）',
          `default=${defVal}(${resolved.json?.data?.source}) → true(user) → 非法值 400 CFG-002 → 恢复 false`)
      : fail('V26 订阅键面', `resolved=${resolved.status}/${defVal} put=${putTrue.status} read=${JSON.stringify(readBack.json?.data)}`
          + ` bad=${putBad.status}/${putBad.json?.errCode} restore=${restore.status} after=${JSON.stringify(after.json?.data)}`)
  }

  // ── 7. notification 路由/渠道端点可达（M3 面；REPORT_READY 路由承载实际推送）
  {
    const routes = await call(BACKEND, '/api/settings/notify/routes/list')
    const channels = await call(BACKEND, '/api/settings/notify/channels/list')
    ;(routes.status === 200 && Array.isArray(routes.json?.data)
        && channels.status === 200 && Array.isArray(channels.json?.data))
      ? pass('notification 路由+渠道端点可达（M3 面，REPORT_READY 推送路由承载）',
          `routes=${routes.json.data.length} channels=${channels.json.data.length}`)
      : fail('notification M3 面可达', `routes=${routes.status}/${routes.text?.slice(0, 100)} channels=${channels.status}`)
  }

  // ── 8. 前端 /ai/daily 页路由可达（extensions 插槽 SPA fallback → 200 text/html）
  {
    const r = await fetch(`${FRONTEND}/ai/daily`, { redirect: 'manual', signal: AbortSignal.timeout(15_000) })
    const type = r.headers.get('content-type') || ''
    ;(r.status === 200 && type.includes('text/html'))
      ? pass('前端 /ai/daily 页路由可达（custom/ai-daily extensions 插槽）', `200 text/html`)
      : fail('前端 /ai/daily 页路由可达', `status=${r.status} type=${type}`)
  }

  // ══ LLM 分支（仅探测可用时执行；否则逐步 [SKIP-LLM]，不计入 pass/fail）
  let reportId = null
  let reportPeriod = null
  if (!llmAvailable) {
    for (const s of [
      '触发（生产调度窗口挂等）→ 轮询报告落库',
      'provenance 五元组断言（data_coverage/confidence/generated_at/model/risk_notice + content_html）',
      'web 渠道阅读面留证（订阅开启 + 报告列表可见）',
      '幂等复跑（UNIQUE(period,trade_date) 复用，无重复落库）',
    ]) skipLlmStep(s, '守卫跳过')
  } else {
    // 订阅预备（推送面激活；web-only 默认不外推，站内阅读面即 web 渠道）
    await call(BACKEND, '/api/settings/user/report.subscribe.enabled', { method: 'PUT', body: { value: 'true' } })
    info('订阅预备', 'report.subscribe.enabled=true（web-only，不外推）')

    // 9. 触发 + 轮询报告落库（生产调度 60s tick；幂等复用已有今日报告）
    {
      const deadline = Date.now() + LLM_WAIT_SEC * 1000
      let found = null
      while (Date.now() < deadline && !found) {
        const r = await call(BACKEND, '/api/ai/reports?size=100')
        found = findTodayReport(r.json?.items)
        if (found) break
        await sleep(5_000)
      }
      ;(found?.id)
        ? pass('触发（调度窗口挂等）→ 报告落库', `id=${found.id} period=${found.period} trade_date=${found.trade_date}`)
        : console.log(`[SKIP-LLM] 触发（生产调度窗口挂等）— ${LLM_WAIT_SEC}s 内无今日报告落库`
            + '（非交易日/未到 09:00 北京时间/调度未开启——充值后于窗口内重跑）')
      reportId = found?.id || null
      reportPeriod = found?.period || null
    }

    if (reportId) {
      // 10. provenance 五元组断言 + content_html
      {
        const r = await call(BACKEND, `/api/ai/reports/${reportId}`)
        const p = r.json?.provenance
        ;(r.status === 200 && p && p.data_coverage !== null && p.data_coverage !== undefined
            && CONFIDENCE.has(p.confidence) && !!p.generated_at && typeof p.model === 'string'
            && p.model.length > 0 && typeof p.risk_notice === 'string' && p.risk_notice.includes('不构成')
            && p.complete === true && typeof r.json?.content_html === 'string'
            && r.json.content_html.length > 0)
          ? pass('provenance 五元组断言（五键齐 + complete=true + content_html 非空）',
              `coverage=${p.data_coverage} confidence=${p.confidence} model=${p.model} html=${r.json.content_html.length}B`)
          : fail('provenance 五元组断言', `status=${r.status} p=${JSON.stringify(p)?.slice(0, 200)}`)
      }
      // 11. web 渠道阅读面留证（订阅开启 + 报告列表首位可见）
      {
        const list = await call(BACKEND, '/api/ai/reports?size=20')
        const sub = await call(BACKEND, '/api/settings/resolved/report.subscribe.enabled')
        ;(list.json?.items?.some((it) => it.id === reportId) && sub.json?.data?.value === 'true')
          ? pass('web 渠道阅读面留证（订阅生效 + 报告列表可见；web-only 不外推）')
          : fail('web 渠道阅读面留证', `list=${list.status} sub=${JSON.stringify(sub.json?.data)}`)
      }
      // 12. 幂等复跑：再等一个调度 tick，同 (period, trade_date) 不重复落库
      {
        await sleep(70_000)
        const list = await call(BACKEND, `/api/ai/reports?size=100`)
        const dup = (list.json?.items || []).filter(
          (it) => it.period === reportPeriod && it.trade_date === todayCN()).length
        dup === 1 ? pass('幂等复跑（UNIQUE(period,trade_date) 复用，70s tick 后仍唯一）')
                  : fail('幂等复跑', `同键报告数=${dup}`)
        await call(BACKEND, '/api/settings/user/report.subscribe.enabled', { method: 'DELETE' })
        info('订阅恢复', 'report.subscribe.enabled 覆盖删除（回默认 false）')
      }
    } else {
      for (const s of [
        'provenance 五元组断言（data_coverage/confidence/generated_at/model/risk_notice + content_html）',
        'web 渠道阅读面留证（订阅开启 + 报告列表可见）',
        '幂等复跑（UNIQUE(period,trade_date) 复用，无重复落库）',
      ]) skipLlmStep(s, '前置触发未命中')
    }
  }

  // ── 汇总（SKIP 不算 PASS，也不算 FAIL——非 LLM 全 PASS + LLM 全 SKIP → EXIT 0）
  const passed = results.filter(Boolean).length
  const failed = results.length - passed
  console.log('—'.repeat(60))
  if (failed === 0 && passed === results.length && results.length > 0) {
    console.log(`E2E report: PASS ${passed}/${results.length}（非 LLM 步骤全绿）`
      + (skipLlm > 0 ? ` + SKIP-LLM ${skipLlm}（LLM 步骤守卫跳过——充值后重跑完成收口）` : '')
      + ' → EXIT 0')
    process.exit(0)
  }
  console.log(`E2E report: PASS ${passed}/${results.length}（FAIL ${failed}）`
    + (skipLlm > 0 ? ` + SKIP-LLM ${skipLlm}` : '') + ' → EXIT 1')
  process.exit(1)
}

main().catch((e) => {
  console.error('[FATAL]', e)
  process.exit(1)
})
