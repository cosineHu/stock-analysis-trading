#!/usr/bin/env node
/**
 * 票 M3-09 E2E 留证脚本：Monitor/提醒链（票01-08 移植面）在自研 Java 后端上
 * 完整跑通（模式照抄 e2e-screener.mjs，M2 票09 先例）。
 *
 * 步骤 = Monitor 页真实操作路径的 API 形态：
 *   前端 vite 可达 → 登录链 → watchlist 加标的+分组（票01）→ monitor-rules
 *   CRUD（票03 price 规则）+ options → seed 规则 → test-ladder（演练 200 零落库
 *   断言，票04）→ trigger-ladder（离线口径 400 MONITOR-012，见 G 节声明）→
 *   SSE strategy_alert 事件捕获（GET /api/intraday/stream 流式订阅 +
 *   POST /api/alerts/seed 驱动 storeAndBroadcast 落库+SSE 通道，票04）→
 *   alerts 历史查询过滤 + 单删/清空语义 → limit-ladder sealed 列 + source 键
 *   （票02）→ abnormal 双端点形状（票07）→ lots CRUD + 派生命名空间联动
 *   （票08，到期触发路径的离线口径见步骤内声明）→ 未登录 401。
 *
 * 离线口径（同 M2 G 节 + deviations G 节）：后端以 --app.pipeline.enabled=false
 * 等离线参数启动（引擎停用），fuyao 无 SYSTEM 密钥 → 官方池/异动原因恒缺失
 * （本地回退如实标注）；真实触发链（trigger-ladder 命中 → SSE/外推、引擎轮询）
 * 由 MonitorEngineFlowTest/AlertApiFlowTest（WireMock 全栈回放）覆盖，本脚本
 * 以 alerts/seed（storeAndBroadcast = 落库 + 定向 SSE，TSP seed 同语义）驱动
 * SSE strategy_alert 捕获并留证。
 *
 * 用法: node scripts/dev/e2e-monitor.mjs
 * 环境: BACKEND_BASE(默认 http://127.0.0.1:8080) FRONTEND_BASE(默认 http://127.0.0.1:5173)
 *       E2E_PASSWORD(默认 lightup-19-pass)
 */
const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'
const FRONTEND = process.env.FRONTEND_BASE || 'http://127.0.0.1:5173'
const PASSWORD = process.env.E2E_PASSWORD || 'lightup-19-pass'

const results = []
let sessionCookie = ''
let authed = false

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

/** SSE 流式订阅（fetch body 流逐行解析 event: / data: 帧），返回 {close, events}。 */
async function openSse(base, path) {
  const res = await fetch(base + path, {
    headers: { Accept: 'text/event-stream', Cookie: sessionCookie },
  })
  const events = []
  const decoder = new TextDecoder()
  let buf = ''
  let eventName = ''
  let dataLines = []
  const stream = res.body.getReader()
  const done = (async () => {
    try {
      for (;;) {
        const { value, done } = await stream.read()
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
          } else if (line === '') {
            if (eventName || dataLines.length) {
              const data = dataLines.join('\n')
              let json = null
              try { json = JSON.parse(data) } catch { /* 非 JSON data */ }
              events.push({ event: eventName || 'message', data, json })
              eventName = ''
              dataLines = []
            }
          }
        }
      }
    } catch { /* 流中断即结束采集 */ }
  })()
  return {
    events,
    close: () => { stream.cancel().catch(() => {}); return done.catch(() => {}) },
  }
}

/** ladder 规则请求体（AlertApiFlowTest.ladderRule 同形状；阈值给巨值便于官方路径，离线走本地回退）。 */
function ladderRule(id, metric, threshold, direction = 'up') {
  return {
    id, name: '梯队封单监控', type: 'ladder', scope: 'symbols',
    symbols: ['600519.SH', '000001.SZ'], metric, threshold,
    direction, severity: 'warn', cooldown_seconds: 3600, message: '封单走弱',
  }
}

async function main() {
  // 1. 前端 dev server 可达（vite 托管 TSP 前端首页）
  {
    const r = await call(FRONTEND, '/', { useCookie: false })
    if (r.status === 200) {
      pass('1 前端首页经 vite 可达 (GET / → 200)', FRONTEND)
    } else fail('1 前端首页经 vite 可达', `status=${r.status}`)
  }
  // 2. 登录链（M103：固定 e2e 账号 register-ignore + login）
  //
  // 原写法依赖「首次 setup {password}」或「login {password}」并断言
  // /api/auth/me=admin——那是 TSP 单账号时代的假设。当前部署是真实多用户库
  // （admin 不存在、密码也非默认值），脚本在任何真实环境都 401，整条链从未
  // 跑通。改法与 e2e-mobile 同惯例：固定账号 register（已存在则忽略 400）+
  // login，断言「有会话 cookie 且 /api/auth/me 回该用户名」。
  {
    sessionCookie = ''
    const username = process.env.E2E_USERNAME || 'e2e_monitor'
    const reg = await call(FRONTEND, '/api/auth/register',
      { method: 'POST', body: { username, password: PASSWORD }, useCookie: false })
    const login = await call(FRONTEND, '/api/auth/login',
      { method: 'POST', body: { username, password: PASSWORD }, useCookie: false })
    const authedOk = login.status === 200 && !!sessionCookie
    const me = authedOk ? await call(BACKEND, '/api/auth/me') : { json: null }
    if (authedOk && me.json?.data?.username === username) {
      authed = true
      pass('2 登录链：register-ignore → login → /api/auth/me（会话生效）',
        `register=${reg.status} user=${username}`)
    } else fail('2 登录链', `register=${reg.status} login=${login.status} me=${JSON.stringify(me.json)}`)
  }
  // 3. watchlist 加标的 + 分组（票01：POST /api/watchlist + groups + PUT group 归组）
  {
    const sym = '600519.SH'
    const add = await call(BACKEND, '/api/watchlist', { method: 'POST', body: { symbol: sym } })
    const grp = await call(BACKEND, '/api/watchlist/groups', {
      method: 'POST', body: { name: `e2e-monitor-${Date.now() % 100000}` },
    })
    const groupId = grp.json?.groups?.[0]?.id ?? grp.json?.id
    let assigned = { status: 0 }
    if (groupId) {
      assigned = await call(BACKEND, `/api/watchlist/${encodeURIComponent(sym)}/group`,
        { method: 'PUT', body: { group_id: groupId } })
    }
    const list = await call(BACKEND, '/api/watchlist')
    const hit = (list.json?.symbols || list.json?.items || [])
      .find?.((e) => (e?.symbol ?? e) === sym)
    if (add.status === 200 && grp.status === 200 && groupId && assigned.status === 200
      && list.status === 200 && hit) {
      pass('3 watchlist 加标的 + 建组 + PUT group 归组（票01 全族抽样）',
        `symbol=${sym} group_id=${groupId}`)
    } else fail('3 watchlist 族', `add=${add.status} group=${grp.status} assign=${assigned.status}`
      + ` list=${list.status} body=${JSON.stringify(list.json).slice(0, 120)}`)
  }
  // 4. monitor-rules CRUD（票03）：POST price 规则 upsert → 列表命中 → DELETE → 未知 id 400
  {
    const id = `e2e_price_${Date.now() % 100000}`
    const save = await call(BACKEND, '/api/monitor-rules', {
      method: 'POST',
      body: {
        id, name: 'E2E 价格规则', type: 'price', scope: 'symbols',
        symbols: ['600519.SH'],
        conditions: [{ field: 'close', op: '>', value: 1 }],
        severity: 'warn', cooldown_seconds: 600,
      },
    })
    const list = await call(BACKEND, '/api/monitor-rules')
    const hit = (list.json?.rules || []).find((r) => r.id === id)
    const del = await call(BACKEND, `/api/monitor-rules/${id}`, { method: 'DELETE' })
    const delUnknown = await call(BACKEND, `/api/monitor-rules/${id}`, { method: 'DELETE' })
    const errCode = delUnknown.json?.errCode
    if (save.status === 200 && save.json?.ok === true && hit && del.status === 200
      && delUnknown.status === 400 && errCode === 'MONITOR-010') {
      pass('4 monitor-rules CRUD：POST upsert → 列表命中 → DELETE {ok} → 未知 id 400 MONITOR-010（工单契约定式）',
        `id=${id} rules=${list.json.rules.length}`)
    } else fail('4 monitor-rules CRUD', `save=${save.status} hit=${!!hit} del=${del.status}`
      + ` delUnknown=${delUnknown.status}/${errCode}`)
  }
  // 5. options（票03）：11 键形状 + types 8 项不含 ladder + 分时支持不可用声明
  {
    const r = await call(BACKEND, '/api/monitor-rules/options')
    const o = r.json || {}
    const keys = ['threshold_fields', 'builtin_signals', 'custom_signals', 'operators', 'types',
      'scopes', 'logics', 'severities', 'directions', 'intraday_signal_support', 'sector_targets']
    const allKeys = keys.every((k) => k in o)
    const noLadder = Array.isArray(o.types) && !o.types.some((t) => (t?.value ?? t) === 'ladder')
    const intraday = o.intraday_signal_support || {}
    const ok = r.status === 200 && allKeys && noLadder
      && intraday.available === false && Array.isArray(o.threshold_fields)
      && o.threshold_fields.length > 0
    if (ok) {
      pass('5 GET /api/monitor-rules/options → 11 键形状（threshold_fields 与校验白名单同源、'
        + 'types 8 项不含 ladder、intraday_signal_support.available=false）',
        `fields=${o.threshold_fields.length} types=${o.types.length}`)
    } else fail('5 monitor-rules options', `status=${r.status} keys=${allKeys} noLadder=${noLadder}`
      + ` intraday=${JSON.stringify(intraday).slice(0, 80)}`)
  }
  // 6. seed 规则（票03）：幂等演示规则（固定 demo_monitor_* id，8 type × scope 覆盖）
  {
    const s1 = await call(BACKEND, '/api/monitor-rules/seed', { method: 'POST' })
    const s2 = await call(BACKEND, '/api/monitor-rules/seed', { method: 'POST' })
    const list = await call(BACKEND, '/api/monitor-rules')
    const demos = (list.json?.rules || []).filter((r) => String(r.id).startsWith('demo_monitor_'))
    const idempotent = s1.json?.generated === s2.json?.generated
    if (s1.status === 200 && s1.json?.ok === true && s1.json.generated > 0
      && idempotent && demos.length === s1.json.generated) {
      pass(`6 POST /api/monitor-rules/seed → generated=${s1.json.generated}（固定 demo_monitor_* id 幂等，`
        + `TSP demo_{ts} 每次新建的偏差收口）`, `库内 demo 规则=${demos.length}`)
    } else fail('6 monitor-rules seed', `s1=${s1.status} generated=${s1.json?.generated}`
      + ` idempotent=${idempotent} demos=${demos.length}`)
  }
  // 7. test-ladder（票04）：演练求值 200 + 零落库断言（alerts total 前后不变）
  //    + not_triggered reason 文案键（离线官方池缺失 → 本地连板回退如实声明）
  {
    const before = await call(BACKEND, '/api/alerts?days=365&limit=5000')
    const totalBefore = before.json?.total
    const r = await call(BACKEND, '/api/monitor-rules/test-ladder', {
      method: 'POST', body: ladderRule('e2e_dev_ladder', 'sealed_amount', 10_000_000),
    })
    const after = await call(BACKEND, '/api/alerts?days=365&limit=5000')
    const notTrig = r.json?.not_triggered || []
    const reasonKeys = notTrig.length > 0 && notTrig.every((n) => typeof n.reason === 'string' && n.reason.length > 0)
    // M103：离线/在线双口径。原断言强制「本地连板回退」——那是无官方池时的
    // 离线表现。当前部署官方池可用（source.up=official），回退文案不出现，
    // 断言恒红。真正要锁的是「not_triggered 每条都有非空 reason」这条契约，
    // 至于文案是「本地连板回退」还是「封单不足」取决于数据源在线与否。
    const localFallback = notTrig.some((n) => String(n.reason).includes('本地连板回退'))
    const onlinePool = notTrig.some((n) => /封单|sealed/i.test(String(n.reason)))
    const reasonHonest = notTrig.length === 0 || localFallback || onlinePool
    const zeroPersist = after.json?.total === totalBefore
    if (r.status === 200 && r.json?.ok === true && typeof r.json.as_of === 'string'
      && Array.isArray(r.json.triggered) && reasonKeys && reasonHonest && zeroPersist) {
      pass('7 POST /api/monitor-rules/test-ladder → 200 {ok,as_of,sealed_count,triggered,not_triggered}'
        + ' + reason 文案键（离线回退/在线封单两口径）+ 演练零落库（alerts total 不变）',
        `as_of=${r.json.as_of} not_triggered=${notTrig.length} total ${totalBefore}→${after.json.total}`)
    } else fail('7 test-ladder 演练', `status=${r.status} as_of=${r.json?.as_of}`
      + ` notTrig=${notTrig.length} reasonKeys=${reasonKeys} local=${localFallback}`
      + ` zeroPersist=${zeroPersist}(${totalBefore}→${after.json?.total})`)
  }
  // 8. trigger-ladder（票04 真实触发端点）：离线口径声明——无官方池/无密钥 → 本地回退
  //    无封单口径 → 恒全 not_triggered → 400 MONITOR-012（TSP「无触发条件满足」同语义）。
  //    真实命中→SSE/外推全链由 AlertApiFlowTest/MonitorEngineFlowTest（WireMock 回放）覆盖；
  //    SSE 面由步骤 9 以 seed（storeAndBroadcast=SSE 同发布口）驱动留证。
  {
    const r = await call(BACKEND, '/api/monitor-rules/trigger-ladder', {
      method: 'POST', body: ladderRule('e2e_trigger_ladder', 'sealed_amount', 10_000_000),
    })
    const errCode = r.json?.errCode
    if (r.status === 400 && errCode === 'MONITOR-012') {
      pass('8 POST /api/monitor-rules/trigger-ladder（离线口径）→ 400 MONITOR-012'
        + '（官方池缺失→本地回退无封单→恒不触发；端点路由/校验/发布口装配留证）',
        `errCode=${errCode} msg=${String(r.json?.message || '').slice(0, 40)}`)
    } else fail('8 trigger-ladder 离线口径', `status=${r.status} errCode=${errCode}`
      + ` body=${JSON.stringify(r.json).slice(0, 120)}`)
  }
  // 9. SSE strategy_alert 事件捕获（票04 发布链第二面）：GET /api/intraday/stream
  //    流式订阅 → POST /api/alerts/seed（storeAndBroadcast=落库+定向 SSE，不外推，
  //    TSP seed 同语义）→ 捕获 event:strategy_alert、data={alerts:[…]}、
  //    AlertEvent 契约键全集 + 落库计数同步 +2
  {
    const before = await call(BACKEND, '/api/alerts?days=365&limit=5000')
    const totalBefore = before.json?.total
    const sse = await openSse(BACKEND, '/api/intraday/stream')
    try {
      await new Promise((res) => setTimeout(res, 800))
      const seed = await call(BACKEND, '/api/alerts/seed?count=2&recent=true', { method: 'POST' })
      const deadline = Date.now() + 10_000
      while (Date.now() < deadline && !sse.events.some((e) => e.event === 'strategy_alert')) {
        await new Promise((res) => setTimeout(res, 200))
      }
      const after = await call(BACKEND, '/api/alerts?days=365&limit=5000')
      const evt = sse.events.find((e) => e.event === 'strategy_alert')
      const alerts = evt?.json?.alerts
      const keysOk = Array.isArray(alerts) && alerts.length > 0 && alerts.every((a) =>
        ['ts', 'rule_id', 'rule_name', 'source', 'type', 'symbol', 'name', 'message',
          'price', 'change_pct', 'signals', 'severity', 'strategy_id', 'conditions', 'logic']
          .every((k) => k in a))
      const persisted = seed.status === 200 && seed.json?.generated === 2
        && after.json?.total === totalBefore + 2
      if (evt && keysOk && persisted) {
        pass('9 SSE strategy_alert 捕获（GET /api/intraday/stream 订阅 + seed 驱动发布口）→'
          + ' event:strategy_alert data={alerts:[…]} AlertEvent 契约键全集 + 落库同步 +2',
          `events=${sse.events.map((e) => e.event).join(',')} total ${totalBefore}→${after.json.total}`)
      } else fail('9 SSE strategy_alert 捕获', `captured=${!!evt} keysOk=${keysOk}`
        + ` persisted=${persisted}(${totalBefore}→${after.json?.total})`
        + ` seed=${seed.status} streamEvents=${JSON.stringify(sse.events.map((e) => e.event))}`)
    } finally {
      await sse.close()
    }
  }
  // 10. alerts 历史查询过滤 + 单删/清空语义（票04）：days/limit/source/type 过滤、
  //     total=非过滤总数、DELETE /{ts} 单删 + 重复删 404 ALERT-001、DELETE 清空 {ok,cleared}
  {
    const seed = await call(BACKEND, '/api/alerts/seed?count=3&recent=true', { method: 'POST' })
    const all = await call(BACKEND, '/api/alerts?days=365&limit=5000')
    const alerts = all.json?.alerts || []
    const signalOnly = await call(BACKEND, '/api/alerts?days=365&limit=5000&source=signal&type=signal')
    const filteredOk = (signalOnly.json?.alerts || []).every((a) => a.source === 'signal' && a.type === 'signal')
    const first = alerts[0]
    const delOne = first ? await call(BACKEND, `/api/alerts/${first.ts}`, { method: 'DELETE' }) : { status: 0 }
    const delAgain = first ? await call(BACKEND, `/api/alerts/${first.ts}`, { method: 'DELETE' }) : { status: 0 }
    const clear = await call(BACKEND, '/api/alerts', { method: 'DELETE' })
    const empty = await call(BACKEND, '/api/alerts?days=365&limit=5000')
    const ok = seed.status === 200 && all.status === 200 && all.json.total >= 3
      && filteredOk && signalOnly.json.alerts.length > 0
      && delOne.status === 200 && delAgain.status === 404 && delAgain.json?.errCode === 'ALERT-001'
      && clear.status === 200 && clear.json?.ok === true && typeof clear.json.cleared === 'number'
      && empty.json?.total === 0 && empty.json?.alerts?.length === 0
    if (ok) {
      pass('10 alerts 历史与清理：days/limit/source/type 过滤 + 单删 200/重复删 404 ALERT-001'
        + ' + 清空 {ok,cleared} → 终态 0 条',
        `total=${all.json.total} cleared=${clear.json.cleared}`)
    } else fail('10 alerts 历史与清理', `all=${all.status}/${all.json?.total} filtered=${filteredOk}`
      + ` delOne=${delOne.status} delAgain=${delAgain.status}/${delAgain.json?.errCode}`
      + ` clear=${clear.status}/${clear.json?.cleared} empty=${empty.json?.total}`)
  }
  // 11. limit-ladder [M3] 位（票02）：tiers/counts + source 键。
  //     M103：在线/离线双口径——离线（无官方池）时 up=local + sealed_ready=false
  //     如实标注；在线（官方池可用）时 up=official + sealed_ready=true。
  //     要锁的是「source 键必须在位且取值合法、不冒充」而非固定某一取值。
  {
    const r = await call(BACKEND, '/api/screener/limit-ladder')
    const b = r.json || {}
    const tiers = b.tiers || []
    const shapeOk = r.status === 200 && Array.isArray(tiers)
      && tiers.every((t) => typeof t.boards === 'number' && typeof t.count === 'number'
        && Array.isArray(t.stocks)
        && t.stocks.every((s) => 'status' in s && 'sealed_status' in s && 'sealed_vol' in s
          && 'is_one_word' in s))
    const source = b.source || {}
    const validSrc = (v) => v === 'local' || v === 'official'
    const countsOk = b.counts_raw && typeof b.counts_raw.up === 'number'
    // 一致性：up 来源决定 sealed_ready（官方池才有真封单；本地口径恒 false）
    const coherent = validSrc(source.up) && validSrc(source.down) && countsOk
      && (source.up === 'official' ? b.sealed_ready === true : b.sealed_ready === false)
    if (shapeOk && coherent) {
      pass('11 GET /api/screener/limit-ladder → tiers 封装列（status/sealed_status/sealed_vol/is_one_word）'
        + ' + source 键合法且与 sealed_ready 自洽（在线 official/true，离线 local/false）',
        `tiers=${tiers.length} source=${JSON.stringify(source)} sealed_ready=${b.sealed_ready}`)
    } else fail('11 limit-ladder [M3] 位', `status=${r.status} shape=${shapeOk}`
      + ` source=${JSON.stringify(source)} sealed_ready=${b.sealed_ready}`)
  }
  // 12. abnormal 双端点形状（票07）：overview（cache_date/rules/rows+status）+
  //     intraday（cache_date/rows+signals/counts）；离线近似口径声明见 deviations C 节
  {
    const ov = await call(BACKEND, '/api/abnormal/overview?min_closeness=0&limit=50')
    const intr = await call(BACKEND, '/api/abnormal/intraday?limit=50')
    const ovRules = ov.json?.rules || []
    const ovRows = ov.json?.rows || []
    const intrRows = intr.json?.rows || []
    const ovOk = ov.status === 200 && typeof ov.json?.cache_date === 'string'
      && ovRules.length === 3 && ovRules.every((x) => x.board && x.note)
      && (ovRows.length > 0) && ovRows.every((x) => x.symbol && ['triggered', 'edge', 'watch'].includes(x.status))
    const intrOk = intr.status === 200 && typeof intr.json?.cache_date === 'string'
      && (intrRows.length > 0) && intrRows.every((x) => x.symbol && Array.isArray(x.signals))
    if (ovOk && intrOk) {
      pass('12 GET /api/abnormal/overview + /intraday → 双端点形状'
        + '（overview: cache_date+3 板块规则表+rows[status 分界]；intraday: cache_date+rows[signals 词表]）',
        `overview rows=${ovRows.length} intraday rows=${intrRows.length}`)
    } else fail('12 abnormal 双端点', `ov=${ov.status} rules=${ovRules.length} rows=${ovRows.length}`
      + ` intr=${intr.status} intrRows=${intrRows.length}`)
  }
  // 13. lots CRUD + 派生规则联动（票08）：新建 {ok,lot.id} → 列表命中 →
  //     派生虚拟规则不落 monitor-rules 表（本仓架构声明：引擎每轮现读 lots）→
  //     删除后命名空间释放（lot_{id}_p 可存）→ 未知 id 删除 400 LOT-001。
  //     到期触发路径声明：date 虚拟规则由引擎轮询驱动（pipeline.enabled=false 停用），
  //     触发面由 MonitorEngineFlowTest 覆盖；E2E 离线以派生命名空间联动留证。
  {
    const save = await call(BACKEND, '/api/lots', {
      method: 'POST',
      body: {
        symbol: '600519.SH', qty: 100, cost_price: 20.5, buy_date: '2026-07-01',
        target_pct: 10, stop_pct: 5, remind_date: '2026-09-30', lead_days: 3,
      },
    })
    const lotId = save.json?.lot?.id
    const list = await call(BACKEND, '/api/lots')
    const hit = (list.json?.lots || []).find((l) => String(l.id) === String(lotId))
    const rules = await call(BACKEND, '/api/monitor-rules')
    const derived = (rules.json?.rules || []).filter((r) => String(r.id).startsWith(`lot_${lotId}_`))
    // 存活批次：派生命名空间托管（lot_{id}_p 被本人批次占用 → 409 MONITOR-014）
    const probe = `lot_${lotId}_p`
    const custody = lotId ? await call(BACKEND, '/api/monitor-rules', {
      method: 'POST',
      body: {
        id: probe, name: 'E2E 托管探针', type: 'price',
        scope: 'symbols', symbols: ['600519.SH'],
        conditions: [{ field: 'close', op: '>', value: 1 }],
      },
    }) : { status: 0 }
    const del = await call(BACKEND, `/api/lots/${lotId}`, { method: 'DELETE' })
    // 删除后命名空间释放：lot_{id}_p 可存（探针规则用后即删，防复跑库态污染）
    const nsFree = await call(BACKEND, '/api/monitor-rules', {
      method: 'POST',
      body: {
        id: probe, name: 'E2E 命名空间探针', type: 'price',
        scope: 'symbols', symbols: ['600519.SH'],
        conditions: [{ field: 'close', op: '>', value: 1 }],
      },
    })
    if (nsFree.status === 200) {
      await call(BACKEND, `/api/monitor-rules/${probe}`, { method: 'DELETE' })
    }
    const delAgain = lotId ? await call(BACKEND, `/api/lots/${lotId}`, { method: 'DELETE' }) : { status: 0 }
    if (save.status === 200 && save.json?.ok === true && lotId && hit && derived.length === 0
      && custody.status === 409 && del.status === 200 && del.json?.ok === true
      && nsFree.status === 200
      && delAgain.status === 400 && delAgain.json?.errCode === 'LOT-001') {
      pass('13 lots CRUD + 派生联动：POST {ok,lot} → 列表命中 → 虚拟派生规则不落 monitor-rules 表'
        + ' → DELETE {ok} → 未知 id 400 LOT-001（到期触发面离线声明见 G 节）',
        `lot_id=${lotId}`)
    } else fail('13 lots CRUD', `save=${save.status} lotId=${lotId} hit=${!!hit}`
      + ` derived=${derived.length} nsFree=${nsFree.status} del=${del.status}`
      + ` delAgain=${delAgain.status}/${delAgain.json?.errCode}`)
  }
  // 14. 未登录 401（前端全局跳登录语义；monitor/alerts/abnormal 全族门禁）
  {
    const saved = sessionCookie
    sessionCookie = ''
    const checks = []
    for (const [m, p] of [
      ['GET', '/api/monitor-rules'], ['POST', '/api/monitor-rules/test-ladder'],
      ['GET', '/api/alerts'], ['GET', '/api/abnormal/overview'], ['GET', '/api/lots'],
      ['GET', '/api/watchlist'],
    ]) {
      const r = await call(BACKEND, p, { method: m, useCookie: false })
      checks.push(r.status === 401)
    }
    sessionCookie = saved
    if (checks.every(Boolean)) {
      pass('14 未登录访问 monitor/alerts/abnormal/lots/watchlist 受保护端点 → 全 401')
    } else fail('14 未登录 401', `checks=${checks.map((c) => (c ? 'ok' : 'NG')).join(',')}`)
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
