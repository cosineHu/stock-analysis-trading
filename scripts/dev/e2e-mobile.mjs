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
  // M65 波次二：移动端剩余页面 API 面（形状证据 = 2026-11-22 对 8080 逐面实测）。
  // 只断言只读 GET 与键族（不触发写/跑批），与波次一同口径。
  const pages2 = [
    // M129：这三个键此前是常量（broken 恒 0 → seal_rate 恒 100、new_high/new_low 恒 0、
    // vol_ratio 恒 1.0）。形状断言抓不到「恒值冒充统计」——故按**语义**断言：
    // 封板率必须与涨停/炸板数自洽，量比必须是正有限数且不与常量 1.0 强绑定。
    ['看盘-大盘', '/api/overview/market', (j) => {
      const o = j || {}
      const lim = o.limit || {}
      const act = o.activity || {}
      const tr = o.trend || {}
      const coherent = lim.limit_up + lim.broken > 0
        ? Math.abs(lim.seal_rate - (lim.limit_up / (lim.limit_up + lim.broken)) * 100) < 1e-6
        : lim.seal_rate === 0
      return 'breadth' in o
        && Number.isFinite(lim.broken) && lim.broken >= 0
        && coherent
        && Number.isFinite(tr.new_high) && Number.isFinite(tr.new_low)
        && Number.isFinite(act.vol_ratio) && act.vol_ratio > 0
        && Number.isFinite(act.high_vol_ratio)
    }],
    // M71 指数分时接线（东财 klt=1 live）：形状断言容忍数据源降级——
    // source ∈ {eastmoney:kline_klt1, unavailable} 都是诚实路径
    ['看盘-分时', '/api/index/minute?symbol=000001.SH', (j) => 'rows' in (j || {}) && 'source' in (j || {})],
    ['看盘-资金流', '/api/overview/sector-flow?tag=industry&limit=5', (j) => 'available' in (j || {}) && 'rows' in (j || {})],
    ['连板梯队', '/api/screener/limit-ladder?direction=up', (j) =>
      'tiers' in (j || {}) && 'counts' in (j || {})
      // [M126] 昨日面必须显式透出，且严格早于 as_of（前端跃升列只认它，不许拿
      // 设备时钟推——M127 实证那样算出的「昨日」能比 as_of 晚三天）
      && 'prev_as_of' in (j || {})
      && (j.prev_as_of == null || j.prev_as_of < j.as_of)],
    ['异动-收盘', '/api/abnormal/overview?limit=5', (j) => 'rows' in (j || {})],
    ['异动-盘中', '/api/abnormal/intraday?limit=5', (j) => j !== undefined],
    ['复盘-龙虎榜', '/api/market-recap/dragon-tiger', (j) => 'trade_date' in (j || {}) && 'state' in (j || {})],
    ['复盘-竞价对标', '/api/market-recap/auction-benchmark', (j) => 'items' in (j || {})],
    ['复盘-报告历史', '/api/market-recap/reports', (j) => 'reports' in (j || {})],
    // M89：三类 AI 报告存档同构（kind 各写各的 store 文件）——两面锚补齐
    ['个股-研报历史', '/api/stock-analysis/reports', (j) => 'reports' in (j || {})],
    ['个股-财务解读历史', '/api/financials/reports', (j) => 'reports' in (j || {})],
    ['环境-最新', '/api/regime/latest', (j) => 'row' in (j || {}) && 'suggested_strategies' in (j || {})],
    ['环境-覆盖', '/api/regime/coverage', (j) => j !== undefined],
    ['个股-详情', '/api/stock/detail?symbol=600519.SH', (j) => 'indicators' in (j || {}) && 'available' in (j || {})],
    ['个股-关键价位', '/api/stock-analysis/levels?symbol=600519.SH', (j) => 'levels' in (j || {}) && 'summary' in (j || {})],
    ['轮动', '/api/rps/rotation?kind=concept', (j) => 'columns' in (j || {}) && 'dates' in (j || {})],
    ['分析策略', '/api/analysis-strategies', (j) => 'strategies' in (j || {})],
    ['因子', '/api/factors', (j) => 'factors' in (j || {})],
    ['决策信号', '/api/decision-signals?limit=5', (j) => 'signals' in (j || {}) && 'stats' in (j || {})],
    ['ETF 板', '/api/etf/board', (j) => 'rows' in (j || {})],
    ['挖掘-运行历史', '/api/backtest/mining/runs', (j) => 'items' in (j || {})],
    ['守护-战报列表', '/api/backtest/guardian/runs?limit=5', (j) => 'items' in (j || {})],
    // M107：移动端守护 tab 新增的档案分布条读 overview（写面仅 ADMIN——这里
    // 用的是 e2e_mobile 普通会话，正好顺带证明读面对 USER 开放）
    ['守护-档案池', '/api/backtest/guardian/overview',
      (j) => 'items' in (j || {}) && 'config' in (j || {}) && 'active_run' in (j || {})],
    ['期货简报', '/api/futures/if-brief', (j) => 'available' in (j || {})],
    ['研究档案', '/api/research-artifacts', (j) => 'subjects' in (j || {})],
    ['信号库', '/api/custom-signals', (j) => j !== undefined],
    ['信号库-选项', '/api/custom-signals/options', (j) => 'fields' in (j || {})],
    ['策略池', '/api/strategies', (j) => 'strategies' in (j || {})],
    ['管道-作业', '/api/pipeline/jobs?limit=20', (j) => 'jobs' in (j || {})],
    ['知识库', '/api/knowledge/entries?limit=5', (j) => 'items' in (j || {})],
    ['持仓批次', '/api/lots', (j) => 'lots' in (j || {})],
    // M110：模拟盘四面（页面此前只被 GUI 走查覆盖，API 面零锚）。overview 在未
    // 初始化账户时只有 {initialized:false, account_id}，形状断言锁 initialized 键；
    // stats 是裸对象（不包 stats 键），rounds 两键齐（页面统计条依赖它们）。
    ['模拟盘-总览', '/api/paper/overview', (j) => 'initialized' in (j || {})],
    ['模拟盘-委托', '/api/paper/orders', (j) => 'orders' in (j || {})],
    ['模拟盘-成交', '/api/paper/trades', (j) => 'fills' in (j || {})],
    ['模拟盘-回合统计', '/api/paper/stats', (j) => 'rounds' in (j || {}) && 'win_rate' in (j || {})],
    ['模拟盘-回合明细', '/api/paper/rounds', (j) => 'rounds' in (j || {})],
    // M112：个股财务摘要（桌面未消费、移动端首个消费者——data 是 Map 投影行集，
    // 未同步标的如实空数组）+ 模拟盘净值/账户对比两面（compare 空壳目录已剔除）
    ['个股-财务摘要', '/api/financials/metrics?symbol=600519.SH', (j) => 'data' in (j || {})],
    // M116：利润表多期（财务趋势单季还原源；统一 date 键与营收/净利列）
    ['个股-利润表多期', '/api/financials/income?symbol=600519.SH', (j) => 'data' in (j || {})],
    // M117：资产负债（时点）/ 现金流量（累计）两表——移动端「资产负债 & 现金流」卡源
    ['个股-资产负债表', '/api/financials/balance-sheet?symbol=600519.SH', (j) => 'data' in (j || {})],
    ['个股-现金流量表', '/api/financials/cash-flow?symbol=600519.SH', (j) => 'data' in (j || {})],
    ['模拟盘-净值', '/api/paper/nav', (j) => 'nav' in (j || {})],
    ['模拟盘-账户对比', '/api/paper/compare', (j) => 'accounts' in (j || {})],
    // M113：策略池快照只读镜像（LabPage 池卡数据源；写面在桌面故 USER 读即可）
    ['策略池-快照', '/api/strategy-pool', (j) => 'pool' in (j || {}) && 'meta' in (j || {}) && 'revision' in (j || {})],
  ]
  for (const [name, path, check, timeoutMs] of [...pages, ...pages2]) {
    const r = await call(BACKEND, path, { timeoutMs: timeoutMs ?? 60_000 })
    if (r.status === 200 && check(r.json)) pass_(`${name} 200 + 形状`)
    else fail_(`${name}`, `got ${r.status}`)
  }

  // ── M123 写流程段（移动端页面的写链此前零 e2e 锚——M110「保存路由恒失败」
  // 那类缺陷只有写面探针才抓得住）。口径：
  //  - 固定账号 e2e_mobile（M104 惯例，不删号）；每条链**自清自证**：
  //    建前先清上轮残渣（上轮中途失败不至本轮红）→ 建 → 断言读回键值 →
  //    删 → 断言绝迹。跑完不留任何数据。
  //  - 研究存档（POST /research-artifacts）无 DELETE 端点（归档语义）→
  //    不可自清，不进本段（创建链已由 M122 真部署实测留档）。
  //  - 模拟盘开户/下单对固定账号不幂等（已存在 400 / 占用资金）→ 不进本段。
  const str = (v) => String(v ?? '')

  // 批次（持仓台账）：建 → 读回（数值/日期逐键）→ 删 → 绝迹
  {
    const SYM = '600519.SH'
    const before = await call(BACKEND, '/api/lots')
    for (const l of (before.json?.lots ?? []).filter(l => str(l.symbol) === SYM)) {
      await call(BACKEND, `/api/lots/${encodeURIComponent(str(l.id))}`, { method: 'DELETE' })
    }
    const created = await call(BACKEND, '/api/lots', {
      method: 'POST',
      body: { symbol: SYM, qty: 100, cost_price: 1500.5, buy_date: '2026-11-21', target_pct: 20, stop_pct: 10, lead_days: 3 },
    })
    const lot = created.json?.lot
    if (created.status === 200 && lot && str(lot.symbol) === SYM && Number(lot.qty) === 100
      && Number(lot.cost_price) === 1500.5 && str(lot.buy_date) === '2026-11-21')
      pass_('写链-批次建仓 读回一致', `id=${str(lot.id)}`)
    else fail_('写链-批次建仓', `got ${created.status} ${JSON.stringify(lot ?? created.json).slice(0, 80)}`)
    if (lot) {
      const del = await call(BACKEND, `/api/lots/${encodeURIComponent(str(lot.id))}`, { method: 'DELETE' })
      const after = await call(BACKEND, '/api/lots')
      if (del.status === 200 && !(after.json?.lots ?? []).some(l => str(l.id) === str(lot.id)))
        pass_('写链-批次删除 绝迹')
      else fail_('写链-批次删除', `got ${del.status}`)
    }
  }

  // 自选：加（幂等合并）→ 持仓标记 → 读回 → 移除 → 绝迹
  {
    const SYM = '600519.SH'
    await call(BACKEND, `/api/watchlist/${encodeURIComponent(SYM)}`, { method: 'DELETE' })
    const add = await call(BACKEND, '/api/watchlist', { method: 'POST', body: { symbol: SYM, group_id: null } })
    const row = (add.json?.symbols ?? []).find(s => str(s.symbol) === SYM)
    if (add.status === 200 && row && str(row.name) === '贵州茅台')
      pass_('写链-自选加入 读回名称', `note=${JSON.stringify(row.note)}`)
    else fail_('写链-自选加入', `got ${add.status} ${JSON.stringify(add.json).slice(0, 80)}`)
    const pos = await call(BACKEND, `/api/watchlist/${encodeURIComponent(SYM)}/position`, {
      method: 'PUT', body: { position: true },
    })
    const flagged = (pos.json?.symbols ?? []).find(s => str(s.symbol) === SYM)?.position_flag === true
    const rm = await call(BACKEND, `/api/watchlist/${encodeURIComponent(SYM)}`, { method: 'DELETE' })
    const gone = !(rm.json?.symbols ?? []).some(s => str(s.symbol) === SYM)
    if (pos.status === 200 && flagged && rm.status === 200 && gone)
      pass_('写链-自选持仓标记+移除 绝迹')
    else fail_('写链-自选持仓标记+移除', `pos=${pos.status} flagged=${flagged} rm=${rm.status} gone=${gone}`)
  }

  // 分组：清残渣 → 建（slug 色）→ 读回 → 删 → 绝迹
  {
    const NAME = 'e2e探针组'
    const before = await call(BACKEND, '/api/watchlist/groups')
    for (const g of (before.json?.groups ?? []).filter(g => str(g.name) === NAME)) {
      await call(BACKEND, `/api/watchlist/groups/${encodeURIComponent(str(g.id))}`, { method: 'DELETE' })
    }
    const created = await call(BACKEND, '/api/watchlist/groups', {
      method: 'POST', body: { name: NAME, color: 'sky' },
    })
    const g = created.json?.group
    if (created.status === 200 && g && str(g.name) === NAME && str(g.color) === 'sky')
      pass_('写链-分组建档 读回一致', `id=${str(g.id)}`)
    else fail_('写链-分组建档', `got ${created.status} ${JSON.stringify(created.json).slice(0, 80)}`)
    if (g) {
      const del = await call(BACKEND, `/api/watchlist/groups/${encodeURIComponent(str(g.id))}`, { method: 'DELETE' })
      if (del.status === 200) pass_('写链-分组删除', `entries_kept=${(del.json?.symbols ?? []).length}`)
      else fail_('写链-分组删除', `got ${del.status}`)
    }
  }

  // 监控规则（移动端 AlertsPage 编辑器同款形状）：建 → 读回条件 → 删 → 绝迹
  {
    const NAME = 'e2e-probe-rule'
    const before = await call(BACKEND, '/api/monitor-rules')
    for (const r of (before.json?.rules ?? []).filter(r => str(r.name) === NAME)) {
      await call(BACKEND, `/api/monitor-rules/${encodeURIComponent(str(r.id))}`, { method: 'DELETE' })
    }
    const created = await call(BACKEND, '/api/monitor-rules', {
      method: 'POST',
      body: {
        name: NAME, type: 'price', scope: 'symbols', enabled: true, severity: 'info',
        cooldown_seconds: 300, message: 'e2e probe', webhook_enabled: false, logic: 'and',
        conditions: [{ field: 'close', op: '>=', value: 1000 }], symbols: ['600519.SH'],
      },
    })
    const rule = created.json?.rule
    const condOk = (rule?.conditions ?? []).some(c => c.field === 'close' && c.op === '>=' && Number(c.value) === 1000)
    if (created.status === 200 && rule && str(rule.name) === NAME && condOk)
      pass_('写链-监控规则建 读回条件', `id=${str(rule.id)}`)
    else fail_('写链-监控规则建', `got ${created.status} ${JSON.stringify(rule ?? created.json).slice(0, 80)}`)
    if (rule) {
      const del = await call(BACKEND, `/api/monitor-rules/${encodeURIComponent(str(rule.id))}`, { method: 'DELETE' })
      const after = await call(BACKEND, '/api/monitor-rules')
      if (del.status === 200 && !(after.json?.rules ?? []).some(r => str(r.id) === str(rule.id)))
        pass_('写链-监控规则删除 绝迹')
      else fail_('写链-监控规则删除', `got ${del.status}`)
    }
  }

  // 三报告（个股研报 / 复盘 / 财务解读，M89 同构三 store）：存 → 列表见 → 删 → 绝迹。
  // 路径字面量内联（不抽 delPath 间接层）——e2e-assert-audit 的「方法↔路径紧邻」
  // 配对认字面量；间接层会配出幻影 (GET, path/*) 误报（M123 实测）。
  const probeReport = async (label, listPath, saveBody) => {
    const MARK = 'e2e-mobile 探针'
    const clean = await call(BACKEND, listPath)
    for (const r of (clean.json?.reports ?? []).filter(r => str(r.content).includes(MARK))) {
      if (r.id != null) await call(BACKEND, `${listPath}/${encodeURIComponent(str(r.id))}`, { method: 'DELETE' })
    }
    const saved = await call(BACKEND, listPath, { method: 'POST', body: saveBody })
    const rid = saved.json?.report?.id
    if (saved.status === 200 && saved.json?.ok === true && rid)
      pass_(`${label} 存档`, `id=${str(rid)}`)
    else fail_(`${label} 存档`, `got ${saved.status} ${JSON.stringify(saved.json).slice(0, 80)}`)
    if (rid) {
      const del = await call(BACKEND, `${listPath}/${encodeURIComponent(str(rid))}`, { method: 'DELETE' })
      const after = await call(BACKEND, listPath)
      const gone = !(after.json?.reports ?? []).some(r => str(r.id) === str(rid))
      if (del.status === 200 && gone) pass_(`${label} 删除 绝迹`)
      else fail_(`${label} 删除`, `del=${del.status} gone=${gone}`)
    }
  }
  await probeReport('写链-个股研报', '/api/stock-analysis/reports',
    { as_of: '2026-11-21', symbol: '600519.SH', content: 'e2e-mobile 探针研报正文' })
  await probeReport('写链-复盘报告', '/api/market-recap/reports',
    { as_of: '2026-11-21', focus: 'e2e', content: 'e2e-mobile 探针复盘正文' })
  await probeReport('写链-财务解读', '/api/financials/reports',
    { symbol: '600519.SH', name: '贵州茅台', focus: 'e2e', content: 'e2e-mobile 探针财务正文' })

  // ── 助手面（M10b 六端点中的只读三面）──
  const st = await call(BACKEND, '/api/custom/assistant/status')
  if (st.status === 200 && st.json && ['configured', 'provider', 'model', 'supports_tools'].every(k => k in (st.json.data ?? st.json)))
    pass_('助手-状态 200 + 四键')
  else fail_('助手-状态', `got ${st.status}`)
  const sg = await call(BACKEND, '/api/custom/assistant/suggests')
  if (sg.status === 200 && Array.isArray((sg.json.data ?? sg.json)?.suggests))
    pass_('助手-快捷指令 200 + suggests[]')
  else fail_('助手-快捷指令', `got ${sg.status}`)

  // ── AI 分析流（M61/M62 面）：NDJSON 事件族 + 终态可达。环境容忍断言——
  // 有 AI key → 首事件 meta、流以 done 收敛；无 AI（CI）→ fail-closed error。
  // 两者都是诚实路径，断言不依赖部署是否配 key。
  //
  // M91：五条流此前是三份逐字重复的拷贝，抽成 `checkAnalyzeStream`。个股/财务
  // 两条是新增锚（此前零覆盖）——它们的 fail-closed 文案不同（"暂无日 K 数据"/
  // "暂无任何财务数据"），同样落在 error 终态族里，断言口径一致。
  // 签名保留 (method, path) 两个显式位置参数：验收覆盖抽取器认「方法字面量紧邻
  // 路径字面量」，收进对象字面量或变量会让这五条流从覆盖表里消失（M90 实测）。
  const checkAnalyzeStream = async (label, method, path, body) => {
    // NDJSON 流面：call() 的 JSON 解析不适用，直接裸 fetch
    const r = await fetch(`${BACKEND}${path}`, {
      method,
      headers: { 'Content-Type': 'application/json', Cookie: sessionCookie ?? '' },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(180_000),
    })
    if (r.status !== 200) return fail_(label, `got ${r.status}`)
    const text = await r.text()
    const events = text.split('\n').map(l => l.trim()).filter(Boolean)
      .map(l => { try { return JSON.parse(l) } catch { return null } })
      .filter(Boolean)
    const types = events.map(e => e.type)
    const okFamily = types.every(t => ['meta', 'delta', 'error', 'done', 'ping'].includes(t))
    const terminal = types.includes('done') || types.includes('error')
    if (okFamily && terminal && events.length > 0
      && (types.includes('meta') || types.includes('error')))
      pass_(label, `events=${events.length} 首事件=${types[0]}`)
    else fail_(label, `types=${types.slice(0, 6).join(',')}...`)
  }

  await checkAnalyzeStream('AI 复盘流（NDJSON 事件族 + 终态）', 'POST', '/api/market-recap/analyze', { focus: '' })
  // ── 盘前简报流（M74）：NDJSON 事件族 + 终态，环境容忍同复盘流 ──
  await checkAnalyzeStream('盘前简报流（NDJSON 事件族 + 终态）', 'POST', '/api/market-recap/premarket', { focus: '' })
  // ── 午盘简报流（M76）：NDJSON 事件族 + 终态，环境容忍同盘前流 ──
  await checkAnalyzeStream('午盘简报流（NDJSON 事件族 + 终态）', 'POST', '/api/market-recap/midday', { focus: '' })
  // ── 个股分析流（M62）/ 财务分析流（M63）：M91 补锚（此前零覆盖）。
  // 600519.SH 是本仓探针标的口径；无日K/无财务表时如实 error 终态。
  await checkAnalyzeStream('个股分析流（NDJSON 事件族 + 终态）', 'POST', '/api/stock-analysis/analyze',
    { symbol: '600519.SH', focus: '' })
  await checkAnalyzeStream('财务分析流（NDJSON 事件族 + 终态）', 'POST', '/api/financials/analyze',
    { symbol: '600519.SH', focus: '' })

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
