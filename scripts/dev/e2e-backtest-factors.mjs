#!/usr/bin/env node
/**
 * 票 M4-11 E2E 留证脚本：回测/因子/跟踪链（票01-10 移植面）在自研 Java 后端上
 * 完整跑通（模式照抄 e2e-monitor.mjs，M3 票09 先例）。
 *
 * 步骤 = Backtest 页 + Factors 页 + 策略观察扩展页真实操作路径的 API 形态：
 *   登录链 → /api/backtest/status（配额/面板缓存遥测）→ 策略回测异步发起
 *   （票03）→ SSE 进度流断言（progress day 单调 + done 全形状）→ 断线重连
 *   拿终态（同 run_id）→ cancel（另一参数任务，终态 error「回测已取消」）→
 *   /run 基础回测（entries/exits 直给）→ 因子目录（79 内置+热度族 + 降级标注，
 *   票05/08）→ validate（OK + E001 两态）→ trial → 因子检验 run（IC 断言，
 *   票07）→ batch（metrics_v2）→ 自定义因子建目（探针）→ candidates CRUD →
 *   注册跟踪注册 + 观测查询空态（票09；记账链路无 HTTP 手动触发端点，由
 *   TrackPipelineFlowTest 直种 listener 覆盖——见步骤内声明）→ 未启用态探测
 *   （optimize/walkforward 翻真契约 + mining 空形，无 5xx）→ 探针清理（candidates/
 *   注册/自定义因子/配额覆盖用后即删）。
 *
 * 离线口径（同 M3 G 节）：后端以 --app.pipeline.enabled=false 等离线参数启动
 * （盘后管道停用 → 注册跟踪记账回调不可达，HTTP 面亦无手动触发端点——票09
 * 声明「重跑 = 管道 rerun 同一幂等键」；全链路记账/幂等/隔离由
 * TrackPipelineFlowTest（直种 onPipelineSucceeded）覆盖）。真实 TSP 数据目录
 * 只读挂载（enriched 241 分区，as_of=2026-09-04）。
 *
 * 用法: node scripts/dev/e2e-backtest-factors.mjs
 * 环境: BACKEND_BASE(默认 http://127.0.0.1:8080) E2E_PASSWORD(默认 lightup-19-pass)
 */
const BACKEND = process.env.BACKEND_BASE || 'http://127.0.0.1:8080'
const PASSWORD = process.env.E2E_PASSWORD || 'lightup-19-pass'

// 真实数据窗口（TSP 数据目录 as_of=2026-09-04；start≈110 交易日 + 引擎前置预热）
const START = '2026-04-01'
const SYMBOLS3 = ['600519.SH', '000001.SZ', '000002.SZ']
// ma_golden_cross：日频 MA 交叉信号在大盘蓝筹上稳定触发（consecutive_limit_ups 需
// 3 连板——流动性样本整窗零信号触发引擎退化态 stats.error=no data or no signals）
const STRATEGY = 'ma_golden_cross'
// 因子检验用 24 只沪深流动性样本（跨主板/创业板/科创板）
const FACTOR_SYMBOLS = [
  '600519.SH', '000001.SZ', '000002.SZ', '600036.SH', '601318.SH', '600030.SH',
  '600900.SH', '601899.SH', '600276.SH', '000333.SZ', '000651.SZ', '002415.SZ',
  '300750.SZ', '601012.SH', '600887.SH', '601166.SH', '600000.SH', '000858.SZ',
  '002594.SZ', '603259.SH', '688981.SH', '600028.SH', '601857.SH', '601398.SH',
]
const CUSTOM_ID = 'uf_e2e_probe' // 自定义因子探针（用户面 id 即 uf_ 前缀模式；注册表 id = u{userId}_uf_e2e_probe）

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

async function call(base, path, { method = 'GET', body, useCookie = true, raw = false } = {}) {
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
  if (raw) return { status: res.status, text }
  let json = null
  try { json = JSON.parse(text) } catch { /* 非 JSON 响应 */ }
  return { status: res.status, json, text }
}

/**
 * SSE 流式订阅（fetch body 流逐行解析 event:/data: 帧，e2e-monitor.mjs 同款）。
 * 返回 {status, events, close, waitTerminal}；waitTerminal 轮询采集直到出现
 * done/error 终态事件或超时。
 */
async function openSse(path, { timeoutMs = 240_000 } = {}) {
  const res = await fetch(BACKEND + path, {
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
        const { value, done: eof } = await stream.read()
        if (eof) break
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
  const close = () => { stream.cancel().catch(() => {}); return done.catch(() => {}) }
  const waitTerminal = async () => {
    const deadline = Date.now() + timeoutMs
    while (Date.now() < deadline) {
      const terminal = events.find((e) => e.event === 'done' || e.event === 'error')
      if (terminal) return terminal
      await sleep(300)
    }
    return null
  }
  return { status: res.status, events, close, waitTerminal }
}

/** 策略回测查询串（stream/keep cancel 与 /strategy/run 体同参数面）。 */
function strategyQs({ strategyId = STRATEGY, symbols = SYMBOLS3, start = START } = {}) {
  const p = new URLSearchParams()
  p.set('strategy_id', strategyId)
  if (symbols) p.set('symbols', symbols.join(','))
  if (start) p.set('start', start)
  return p.toString()
}

async function main() {
  // 1. 登录链（M103：固定 e2e 账号 register-ignore + login）+ 未登录 401 抽查
  //
  // 原写法依赖「首次 setup {password}」/「login {password}」+ 断言 me=admin——
  // TSP 单账号时代假设。真实多用户库下 admin 密码非默认值，整链恒 401。
  {
    const unauth = await call(BACKEND, '/api/factors', { useCookie: false })
    sessionCookie = ''
    const username = process.env.E2E_USERNAME || 'e2e_backtest'
    const reg = await call(BACKEND, '/api/auth/register',
      { method: 'POST', body: { username, password: PASSWORD }, useCookie: false })
    const login = await call(BACKEND, '/api/auth/login',
      { method: 'POST', body: { username, password: PASSWORD }, useCookie: false })
    const authedOk = login.status === 200 && !!sessionCookie
    const me = authedOk ? await call(BACKEND, '/api/auth/me') : { json: null }
    if (authedOk && me.json?.data?.username === username && unauth.status === 401) {
      pass('1 登录链：register-ignore → login → /api/auth/me（会话生效）+ 未登录 /api/factors 401',
        `register=${reg.status} user=${username}`)
    } else {
      fail('1 登录链', `register=${reg.status} login=${login.status} me=${JSON.stringify(me.json)} unauth=${unauth.status}`)
    }
  }
  // 1.5 环境预备：抬升本机回测日配额（USER 覆盖，缺省 10——两遍复跑余量），收口步恢复
  {
    const set = await call(BACKEND, '/api/settings/user/quota.backtest.daily',
      { method: 'PUT', body: { value: '50' } })
    info('配额预备', `PUT /api/settings/user/quota.backtest.daily=50 → ${set.status}（收口步删除覆盖）`)
  }
  // 2. GET /api/backtest/status → available + quota 面板 + panel_cache 遥测
  {
    const r = await call(BACKEND, '/api/backtest/status')
    const q = r.json?.quota || {}
    const pc = r.json?.panel_cache || {}
    const ok = r.status === 200 && r.json?.available === true
      && ['daily_limit', 'used_today', 'remaining', 'running'].every((k) => k in q)
      && ['compute_count', 'hit_count', 'reuse_count', 'compute_millis', 'job_count']
        .every((k) => k in pc)
    if (ok) {
      pass('2 GET /api/backtest/status → {available, quota{daily_limit,used_today,remaining,running},'
        + ' panel_cache{compute_count,hit_count,reuse_count,compute_millis,job_count}}（本仓扩展遥测面板）',
        `quota ${q.used_today}/${q.daily_limit} running=${q.running}`)
    } else fail('2 backtest/status', `status=${r.status} body=${JSON.stringify(r.json).slice(0, 160)}`)
  }
  // 3. POST /strategy/run 异步发起（本仓偏离 TSP 同步契约——工单授权/ deviations 记录）
  {
    const r = await call(BACKEND, '/api/backtest/strategy/run', {
      method: 'POST',
      body: { strategy_id: STRATEGY, symbols: SYMBOLS3, start: START },
    })
    const b = r.json || {}
    globalThis.launchRunId = b.run_id
    const ok = r.status === 200 && b.ok === true && typeof b.run_id === 'string'
      && typeof b.job_key === 'string' && ['running', 'done'].includes(b.status)
    if (ok) {
      pass('3 POST /api/backtest/strategy/run → {ok, run_id, job_key, status}（异步发起，'
        + 'run_id=job_key=全参数摘要 md5 前 12 位）',
        `strategy=${STRATEGY} symbols=${SYMBOLS3.length} run_id=${b.run_id} status=${b.status}`)
    } else fail('3 strategy/run', `status=${r.status} body=${JSON.stringify(b).slice(0, 160)}`)
  }
  // 4. GET /strategy/stream SSE：progress（day 单调 + 全键）→ done 全形状。
  //    【双 run_id 语义】发起侧 run_id/job_key = job 标识（参数摘要 md5 前 12 位）；
  //    done 负载内 run_id = 每次结果的 uuid 短码（TSP 同款）——两者不同源，此处以
  //    「同参再发起 → status=done + result 存回」证明流与发起侧命中同一 job。
  {
    const qs = strategyQs()
    const sse = await openSse(`/api/backtest/strategy/stream?${qs}`)
    try {
      if (sse.status !== 200) {
        fail('4 strategy/stream SSE', `connect status=${sse.status}`)
      } else {
        const terminal = await sse.waitTerminal()
        const progress = sse.events.filter((e) => e.event === 'progress').map((e) => e.json)
        const keysOk = progress.length > 0 && progress.every((p) =>
          ['day', 'total', 'date', 'equity'].every((k) => k in p))
        const monotonic = progress.every((p, i) => i === 0 || p.day > progress[i - 1].day)
        const doneJson = terminal?.event === 'done' ? terminal.json : null
        globalThis.doneRunId = doneJson?.run_id || null
        const shapeOk = !!doneJson && typeof doneJson.run_id === 'string'
          && doneJson.config != null && doneJson.stats != null
          && Array.isArray(doneJson.equity_curve) && doneJson.equity_curve.length > 0
          && Array.isArray(doneJson.trades) && Array.isArray(doneJson.per_symbol_stats)
        const statsOk = !!doneJson && ['total_return', 'annual_return', 'max_drawdown',
          'sharpe', 'win_rate', 'n_trades'].every((k) => k in doneJson.stats)
          && doneJson.stats.error == null
        const relaunch = await call(BACKEND, '/api/backtest/strategy/run', {
          method: 'POST', body: { strategy_id: STRATEGY, symbols: SYMBOLS3, start: START },
        })
        const sameJob = relaunch.json?.run_id === globalThis.launchRunId
          && relaunch.json?.status === 'done' && relaunch.json?.result != null
        if (terminal?.event === 'done' && keysOk && monotonic && shapeOk && statsOk && sameJob) {
          pass('4 GET /api/backtest/strategy/stream → SSE progress{day,total,date,equity} day 单调'
            + ' + done 全形状（run_id/config/stats 六键/equity_curve/trades/per_symbol_stats）'
            + ' + 同参再发起 status=done 回存同一结果（job 复用语义）',
            `progress=${progress.length} days ${progress[0]?.day}→${progress.at(-1)?.day}`
            + ` equity_points=${doneJson.equity_curve.length} trades=${doneJson.trades.length}`
            + ` n_trades=${doneJson.stats.n_trades} result_run_id=${doneJson.run_id}`)
        } else {
          fail('4 strategy/stream SSE', `terminal=${terminal?.event} progress=${progress.length}`
            + ` keysOk=${keysOk} monotonic=${monotonic} shapeOk=${shapeOk} statsOk=${statsOk}`
            + ` sameJob=${sameJob} events=${sse.events.map((e) => e.event).join(',')}`
            + ` doneHead=${JSON.stringify(doneJson).slice(0, 120)}`)
        }
      }
    } finally {
      await sse.close()
    }
  }
  // 5. 断线重连：同参二次 stream（job 已终态）→ progress 历史回放 + 同一结果 run_id 终态
  {
    const qs = strategyQs()
    const sse = await openSse(`/api/backtest/strategy/stream?${qs}`)
    try {
      const terminal = await sse.waitTerminal()
      const doneJson = terminal?.event === 'done' ? terminal.json : null
      const replayed = sse.events.filter((e) => e.event === 'progress').length
      const sameResult = doneJson && doneJson.run_id === globalThis.doneRunId
      if (sameResult && doneJson.equity_curve?.length > 0) {
        pass('5 断线重连：同参二次 stream → job 终态留存（progress 历史回放）→ done 同一'
          + ' result run_id 完整结果（TTL 注册表重连语义；双 run_id 语义见步骤 4 注）',
          `run_id=${doneJson.run_id} replay_progress=${replayed}`
          + ` equity_points=${doneJson.equity_curve.length}`)
      } else {
        fail('5 断线重连', `terminal=${terminal?.event} run_id=${doneJson?.run_id}`
          + ` expected=${globalThis.doneRunId} events=${sse.events.map((e) => e.event).join(',')}`)
      }
    } finally {
      await sse.close()
    }
  }
  // 6. cancel：另一参数任务（全市场缺省窗——装载秒级留竞态窗）→ {ok:true} →
  //    重连同 qs 拿终态 error「回测已取消」。initial_capital 作逐次 nonce（canonical
  //    key 成员）——注册表 TTL 300s 内上一遍被取消任务的 error 终态不失效，复用
  //    同参任务会拿到旧终态而非新任务。
  {
    const nonce = 100_000 + (Date.now() % 10_000)
    const qs = strategyQs({ symbols: null, start: null })
      + `&initial_capital=${nonce}`
    const launch = await call(BACKEND, '/api/backtest/strategy/run', {
      method: 'POST', body: { strategy_id: STRATEGY, initial_capital: nonce },
    })
    const cancel = await call(BACKEND, '/api/backtest/strategy/cancel',
      { method: 'POST', body: { qs } })
    const sse = await openSse(`/api/backtest/strategy/stream?${qs}`)
    try {
      const terminal = await sse.waitTerminal()
      const errMsg = terminal?.json?.message || ''
      if (launch.json?.ok === true && launch.json?.status === 'running'
        && cancel.status === 200 && cancel.json?.ok === true
        && terminal?.event === 'error' && errMsg.includes('回测已取消')) {
        pass('6 POST /api/backtest/strategy/cancel {qs 原样回传} → {ok:true}（运行中任务终止）'
          + ' + 重连同 qs → 终态 error「回测已取消」（cancel 有终态不悬挂）',
          `launch=${launch.json.run_id} terminal=${terminal.event} message=${errMsg.slice(0, 24)}`)
      } else {
        fail('6 strategy/cancel', `launch=${launch.status}/${launch.json?.status}`
          + ` cancel=${cancel.status}/${JSON.stringify(cancel.json)}`
          + ` terminal=${terminal?.event}/${errMsg.slice(0, 30)}`)
      }
    } finally {
      await sse.close()
    }
  }
  // 7. POST /run 基础回测（entries/exits 策略 id 直给 → 同一 matrix 引擎，不引 vectorbt）
  {
    const r = await call(BACKEND, '/api/backtest/run', {
      method: 'POST',
      body: {
        symbols: SYMBOLS3, entries: [STRATEGY], exits: [STRATEGY],
        matching: 'close_t', start: START,
      },
    })
    const b = r.json || {}
    const ok = r.status === 200 && typeof b.run_id === 'string' && b.stats != null
      && typeof b.stats.total_return === 'number'
      && Array.isArray(b.equity_curve) && b.equity_curve.length > 0
      && Array.isArray(b.trades) && Array.isArray(b.per_symbol_stats)
    if (ok) {
      pass('7 POST /api/backtest/run（entries/exits 直给）→ BacktestResult'
        + ' {run_id, config, stats, equity_curve, trades, per_symbol_stats}（matrix 引擎重实现）',
        `equity_points=${b.equity_curve.length} trades=${b.trades.length}`
        + ` total_return=${b.stats.total_return.toFixed(4)}`)
    } else fail('7 基础回测 /run', `status=${r.status} body=${JSON.stringify(b).slice(0, 160)}`)
  }
  // 8. GET /api/factors 因子目录：79 内置+热度族（stock）/ 70（etf——热度+财务仅股票）
  //    + 降级标注（available=false 附 missing_dependencies 非空）+ 非法 asset_type 400
  {
    const stock = await call(BACKEND, '/api/factors')
    const etf = await call(BACKEND, '/api/factors?asset_type=etf')
    const bad = await call(BACKEND, '/api/factors?asset_type=index')
    const factors = stock.json?.factors || []
    const degraded = factors.filter((f) => f.available === false)
    const degradedAnnotated = degraded.every((f) => (f.missing_dependencies || []).length > 0)
    const heatIds = ['heat_rank_level', 'heat_rank_change']
    const heatPresent = heatIds.every((h) => factors.some((f) => f.id === h))
    const shapeOk = factors.length > 0 && factors.every((f) =>
      ['id', 'label', 'group', 'kind', 'available', 'missing_dependencies'].every((k) => k in f))
    if (stock.status === 200 && etf.status === 200 && bad.status === 400
      && factors.length === 79 && etf.json?.factors?.length === 70
      && degraded.length >= 13 && degradedAnnotated && heatPresent && shapeOk) {
      pass('8 GET /api/factors → 79 项（77 内置 + 热度族 2；etf 过滤 70 = 热度/财务仅股票）'
        + ' + 降级标注（available=false 全带 missing_dependencies——turnover 系/财务系/热度族'
        + ' null 不补零）+ 非法 asset_type 400',
        `stock=${factors.length} etf=${etf.json.factors.length} degraded=${degraded.length}`)
    } else {
      fail('8 因子目录', `stock=${stock.status}/${factors.length} etf=${etf.status}/${etf.json?.factors?.length}`
        + ` bad=${bad.status} degraded=${degraded.length} annotated=${degradedAnnotated}`
        + ` heat=${heatPresent} shape=${shapeOk}`)
    }
  }
  // 9. POST /api/factors/validate 两态：编译 OK 形状 + E001 结构化错误（200 ok:false 可编程判别）
  //    + 自定义因子探针建档（收口步删除）
  {
    const okF = await call(BACKEND, '/api/factors/validate',
      { method: 'POST', body: { formula: 'rank(-ts_sum(change_pct, 5))' } })
    const e001 = await call(BACKEND, '/api/factors/validate',
      { method: 'POST', body: { formula: 'clos + 1' } })
    const empty = await call(BACKEND, '/api/factors/validate',
      { method: 'POST', body: { formula: '' } })
    const create = await call(BACKEND, '/api/factors/custom', {
      method: 'POST',
      body: { id: CUSTOM_ID, label: 'E2E 探针因子', group: '自定义', formula: 'rank(close)',
        description: 'e2e probe (deleted by cleanup)', direction: 'high' },
    })
    const catalog = await call(BACKEND, '/api/factors')
    const inCatalog = (catalog.json?.factors || []).some((f) => f.id.endsWith(`_${CUSTOM_ID}`))
    const okOk = okF.status === 200 && okF.json?.ok === true
      && (okF.json?.errors || []).length === 0
      && (okF.json?.dependencies || []).includes('change_pct')
      && typeof okF.json?.warmup_bars === 'number' && okF.json?.cross_sectional === true
    const e001Ok = e001.status === 200 && e001.json?.ok === false
      && e001.json?.errors?.[0]?.code === 'E001'
    const emptyOk = empty.status === 400
    const createOk = create.status === 200 && create.json?.ok === true
      && typeof create.json?.id === 'string' && typeof create.json?.version === 'number'
    if (okOk && e001Ok && emptyOk && createOk && inCatalog) {
      pass('9 POST /api/factors/validate → 编译 OK {ok,errors:[],dependencies,warmup_bars,'
        + 'cross_sectional} + E001 两态（未知标识 ok:false + errors[0].code=E001 可编程判别，'
        + 'TSP 200 载荷式错误同构）+ 空公式 400 + 探针自定义因子建档入目录',
        `deps=${(okF.json.dependencies || []).join('/')} e001=${e001.json.errors[0].code}`
        + ` probe=${create.json.id} v${create.json.version}`)
    } else {
      fail('9 factors/validate', `okF=${okF.status}/${okF.json?.ok} e001=${e001.status}/${e001.json?.errors?.[0]?.code}`
        + ` empty=${empty.status} create=${create.status}/${JSON.stringify(create.json).slice(0, 80)}`
        + ` inCatalog=${inCatalog}`)
    }
  }
  // 10. POST /api/factors/trial：小样本截面 Rank IC 快照（真实数据）
  {
    const r = await call(BACKEND, '/api/factors/trial',
      { method: 'POST', body: { formula: 'rank(close)', days: 40 } })
    const b = r.json || {}
    const nDates = b.n_dates || 0
    const seriesOk = Array.isArray(b.ic_series) && b.ic_series.length === nDates
      && (b.ic_series[0] ?? {}).date != null && 'ic' in (b.ic_series[0] ?? {})
      && (b.ic_series[0] ?? {}).n_symbols >= 2
    if (r.status === 200 && b.ok === true && nDates > 0
      && typeof b.ic_mean === 'number' && b.ic_mean >= -1 && b.ic_mean <= 1
      && 'ir' in b && 'ic_win_rate' in b && seriesOk) {
      pass('10 POST /api/factors/trial {formula,days∈[20,120]} → {ok,n_dates,ic_mean,ir,'
        + 'ic_win_rate,null_ratio,ic_series[date/ic/n_symbols]}（真实数据截面 IC 快照）',
        `n_dates=${nDates} ic_mean=${b.ic_mean.toFixed(4)} win_rate=${b.ic_win_rate}`)
    } else fail('10 factors/trial', `status=${r.status} body=${JSON.stringify(b).slice(0, 160)}`)
  }
  // 11. POST /api/backtest/factor/run 单因子检验：IC 断言 + 分层/多空/换手形状 + 未知因子 400
  {
    const r = await call(BACKEND, '/api/backtest/factor/run', {
      method: 'POST',
      body: { factor_name: 'momentum_20d', symbols: FACTOR_SYMBOLS, rebalance: 'daily', start: START },
    })
    const b = r.json || {}
    const icOk = r.status === 200 && b.error == null
      && b.methodology_version === 'factor_v2'
      && typeof b.ic_mean === 'number' && Number.isFinite(b.ic_mean)
      && typeof b.ic_std === 'number' && typeof b.ir === 'number'
      && Array.isArray(b.ic_series) && b.ic_series.length >= 5
      && b.group_stats?.length === 5
      && b.long_short_stats?.executable_short === false
      && b.long_short_nav?.length === b.group_nav?.length
      && b.coverage >= 0 && b.coverage <= 1 && b.turnover >= 0 && b.turnover <= 1
      && b.yearly_ic?.length >= 1 && b.ic_decay?.length === 3
      && typeof b.run_id === 'string' && b.run_id.length === 10
    const unknown = await call(BACKEND, '/api/backtest/factor/run',
      { method: 'POST', body: { factor_name: 'nope' } })
    if (icOk && unknown.status === 400) {
      pass('11 POST /api/backtest/factor/run（momentum_20d×24 标的）→ Rank IC 日序列'
        + '（ic_mean/ic_std/ir 有限值）+ ic_series/group_stats(5)/long_short（executable_short=false'
        + ' A 股无券源口径）/coverage/turnover/yearly_ic/ic_decay(3)/run_id + 未知因子 400',
        `ic_mean=${b.ic_mean.toFixed(4)} ir=${b.ir.toFixed(3)} ic_days=${b.ic_series.length}`
        + ` coverage=${b.coverage.toFixed(2)}`)
    } else {
      fail('11 factor/run', `status=${r.status} error=${JSON.stringify(b.error)}`
        + ` ic_mean=${b.ic_mean} unknown=${unknown.status} body=${JSON.stringify(b).slice(0, 120)}`)
    }
  }
  // 12. POST /api/backtest/factor/batch：去重保序 + metrics_v2（NW HAC t / BH-FDR q）
  {
    const r = await call(BACKEND, '/api/backtest/factor/batch', {
      method: 'POST',
      body: { factor_names: ['momentum_20d', 'rsi_14'], symbols: FACTOR_SYMBOLS,
        rebalance: 'daily', start: START },
    })
    const items = r.json?.results || []
    const ok = r.status === 200 && items.length === 2 && items.every((it) =>
      it.error == null && typeof it.t_naive === 'number' && typeof it.t_newey_west === 'number'
      && it.nw_lag === 1 && it.p_value >= 0 && it.p_value <= 1
      && it.q_value >= 0 && it.q_value <= 1 && it.methodology_version === 'factor_v2'
      && 'long_short_return' in it && 'coverage' in it && 'turnover' in it)
    if (ok) {
      pass('12 POST /api/backtest/factor/batch → results 去重保序（2）+ metrics_v2 全键'
        + '（t_naive/t_newey_west/nw_lag/p_value/q_value——多重检验不自欺）',
        items.map((it) => `${it.factor_name}:t=${it.t_newey_west.toFixed(2)},q=${it.q_value.toFixed(3)}`)
          .join(' | '))
    } else fail('12 factor/batch', `status=${r.status} items=${items.length}`
      + ` body=${JSON.stringify(r.json).slice(0, 160)}`)
  }
  // 13. candidates 基础 CRUD（票07：promote/publish 升格归 M4.5）——探针用后即删
  {
    const name = `e2e_candidate_${Date.now() % 100000}`
    const created = await call(BACKEND, '/api/backtest/candidates', {
      method: 'POST',
      body: { kind: 'factor', name, source_id: 'momentum_20d',
        config: { factor_name: 'momentum_20d', start: START },
        metrics: { ic_mean: 0.03 }, data_as_of: '2026-09-04' },
    })
    const id = created.json?.id
    const list1 = await call(BACKEND, '/api/backtest/candidates')
    const hit = (list1.json?.items || []).some((c) => c.id === id)
    const patched = await call(BACKEND, `/api/backtest/candidates/${id}`,
      { method: 'PATCH', body: { status: 'validated' } })
    const patchEmpty = await call(BACKEND, `/api/backtest/candidates/${id}`,
      { method: 'PATCH', body: {} })
    const del = await call(BACKEND, `/api/backtest/candidates/${id}`, { method: 'DELETE' })
    const list2 = await call(BACKEND, '/api/backtest/candidates')
    const gone = !(list2.json?.items || []).some((c) => c.id === id)
    if (created.status === 200 && typeof id === 'string' && id.length === 32
      && created.json?.status === 'pending' && hit
      && patched.status === 200 && patched.json?.status === 'validated'
      && patchEmpty.status === 400 && del.json?.ok === true && gone) {
      pass('13 candidates CRUD：POST {id(32),status:pending} → GET 命中 → PATCH status=validated'
        + ' → 双缺省 PATCH 400 → DELETE {ok} → 复查无残留（探针用后即删）',
        `id=${id.slice(0, 8)}… name=${name}`)
    } else {
      fail('13 candidates CRUD', `created=${created.status}/${id} hit=${hit}`
        + ` patched=${patched.status}/${patched.json?.status} patchEmpty=${patchEmpty.status}`
        + ` del=${del.status}/${JSON.stringify(del.json)} gone=${gone}`)
    }
  }
  // 14. 注册跟踪（票09，workbench COLA Response）：注册 CRUD + 观测查询空态。
  //     【离线口径声明】记账链路 = PipelineCompletionListener 盘后回调（enriched 就绪
  //     即跑），HTTP 面无手动触发端点（票09：「重跑 = 管道 rerun 同一幂等键」）；
  //     本脚本离线参数下管道停用 → 记账不可达。全链路（回调增量/幂等覆盖/隔离/
  //     停跑）由 TrackPipelineFlowTest 直种 onPipelineSucceeded 覆盖——本步以注册
  //     CRUD + 观测三视图空态留证（EmptyState 契约）。
  {
    const created = await call(BACKEND, '/api/track/registrations', {
      method: 'POST',
      body: { strategy_ref: STRATEGY, symbols: ['600519.SH'], start_date: '2026-06-01' },
    })
    const reg = created.json?.data || {}
    const id = reg.id
    const list1 = await call(BACKEND, '/api/track/registrations')
    const hit = (list1.json?.data || []).some((x) => x.id === id)
    const equity = await call(BACKEND, `/api/track/registrations/${id}/equity`)
    const positions = await call(BACKEND, `/api/track/registrations/${id}/positions`)
    const signals = await call(BACKEND, `/api/track/registrations/${id}/signals`)
    const emptyOk = created.json?.success === true
      && equity.json?.data?.points?.length === 0
      && positions.json?.data?.positions?.length === 0 && positions.json?.data?.as_of === null
      && signals.json?.data?.signals?.length === 0
    const paused = await call(BACKEND, `/api/track/registrations/${id}/pause`, { method: 'POST' })
    const resumed = await call(BACKEND, `/api/track/registrations/${id}/resume`, { method: 'POST' })
    const del = await call(BACKEND, `/api/track/registrations/${id}`, { method: 'DELETE' })
    const list2 = await call(BACKEND, '/api/track/registrations')
    const gone = !(list2.json?.data || []).some((x) => x.id === id)
    if (created.status === 200 && typeof id === 'number' && reg.status === 'ACTIVE'
      && reg.strategy_ref === STRATEGY && hit && emptyOk
      && paused.json?.data?.status === 'PAUSED' && resumed.json?.data?.status === 'ACTIVE'
      && del.json?.success === true && gone) {
      pass('14 /api/track/registrations：POST 注册 {id,status:ACTIVE,strategy_ref} → 列表命中'
        + ' → 观测三视图空态（equity.points=[] / positions=[] as_of=null / signals=[]）'
        + ' → pause PAUSED → resume ACTIVE → 注销级联删无残留'
        + '（记账回调链路由 TrackPipelineFlowTest 直种 listener 覆盖，离线声明见步骤注）',
        `reg_id=${id}`)
    } else {
      fail('14 track 注册', `created=${created.status}/${JSON.stringify(created.json).slice(0, 100)}`
        + ` hit=${hit} emptyOk=${emptyOk} paused=${paused.json?.data?.status}`
        + ` resumed=${resumed.json?.data?.status} del=${del.status} gone=${gone}`)
    }
  }
  // 15. optimize/walkforward 族翻真探测（§四十三-2，原 M4.5 501 占位契约翻面）：
  //     preview ×2 真形 200 / stream ×2 连接前预检 400（缺参不占流槽）/ cancel ×2
  //     未知 job_key {ok:false}；mining 顺延面不变（runs 空形/config 默认/
  //     availability eligible=false + 任务创建 501）——全程无 5xx
  {
    const optPreview = await call(BACKEND,
      '/api/backtest/optimize-robust/preview?start=2026-01-01&end=2026-04-10&k_segments=3')
    const wfPreview = await call(BACKEND,
      '/api/backtest/walkforward/preview?start=2026-01-01&end=2026-11-01'
      + '&train_days=100&test_days=30&step_days=100')
    const optStream = await call(BACKEND, '/api/backtest/optimize-robust/stream')
    const wfStream = await call(BACKEND, '/api/backtest/walkforward/stream')
    const optCancel = await call(BACKEND, '/api/backtest/optimize-robust/cancel',
      { method: 'POST', body: { job_key: 'e2e-none' } })
    const wfCancel = await call(BACKEND, '/api/backtest/walkforward/cancel',
      { method: 'POST', body: { job_key: 'e2e-none' } })
    const runs = await call(BACKEND, '/api/backtest/mining/runs')
    const config = await call(BACKEND, '/api/backtest/mining/config')
    const avail = await call(BACKEND, '/api/backtest/mining/availability')
    const createRun = await call(BACKEND, '/api/backtest/mining/runs', { method: 'POST', body: {} })
    const auto = await call(BACKEND, '/api/backtest/mining/auto', { method: 'POST', body: {} })
    const ok = optPreview.status === 200 && optPreview.json?.k_segments === 3
      && Array.isArray(optPreview.json?.windows) && optPreview.json.windows.length === 3
      && wfPreview.status === 200 && wfPreview.json?.n_folds >= 2
      && optStream.status === 400 && wfStream.status === 400
      && optCancel.status === 200 && optCancel.json?.ok === false
      && wfCancel.json?.ok === false
      && runs.status === 200 && Array.isArray(runs.json?.items) && runs.json.items.length === 0
      && config.status === 200 && typeof config.json?.mining_schedule_enabled === 'boolean'
      // M103：weekday 是**可配置的运行态**（0..4，用户可在设置页改），原断言
      // 硬编码 4（代码默认值）会在任何改过配置的部署上恒红。锁「域内」而非具体值。
      && Number.isInteger(config.json?.mining_schedule_weekday)
      && config.json.mining_schedule_weekday >= 0 && config.json.mining_schedule_weekday <= 4
      && typeof config.json?.mining_schedule_budget_profile === 'string'
      && avail.status === 200 && typeof avail.json?.eligible === 'boolean'
      && typeof avail.json?.trading_bars === 'number'   // 真实数据面 bars>0；空面=0，契约只锁类型
      && createRun.status === 400 && String(createRun.json?.errCode).includes('MINING')
      && auto.status === 400 && String(auto.json?.errCode).includes('MINING')
    if (ok) {
      pass('15 optimize/walkforward 翻真探测：preview ×2 真形 200（K 窗 3 段 / WF ≥2 折）'
        + ' + stream 预检 400 + cancel {ok:false}；mining runs {items:[]} / config 默认形'
        + ' / availability 布尔/数值形状（bars 数随数据面，不硬编码） / runs+auto 业务校验 400（MINING 信封——M4.5 sidecar'
        + ' 翻真后参数 fail-closed，§四十三-2 翻真无 5xx）',
        `optPreview=${optPreview.status} wfPreview=${wfPreview.status}/${wfPreview.json?.n_folds}`
        + ` optStream=${optStream.status} wfStream=${wfStream.status}`
        + ` optCancel=${optCancel.json?.ok} runs=${runs.status}`
        + ` create=${createRun.status} auto=${auto.status}`)
    } else {
      fail('15 optimize/walkforward 翻真探测',
        `optPreview=${optPreview.status}/${JSON.stringify(optPreview.json).slice(0, 120)}`
        + ` wfPreview=${wfPreview.status}/${wfPreview.json?.n_folds}`
        + ` optStream=${optStream.status} wfStream=${wfStream.status}`
        + ` optCancel=${optCancel.json?.ok} runs=${runs.status}/${JSON.stringify(runs.json)}`
        + ` config=${config.status} avail=${avail.status}/${avail.json?.eligible}`
        + ` create=${createRun.status} auto=${auto.status}`)
    }
  }
  // 16. 探针清理 sweep：自定义因子（force 越过引用检查）+ 配额覆盖恢复 + 残留复查
  {
    const delFactor = await call(BACKEND,
      `/api/factors/custom/${CUSTOM_ID}?force=true`, { method: 'DELETE' })
    const delAgain = await call(BACKEND, `/api/factors/custom/${CUSTOM_ID}`, { method: 'DELETE' })
    const quotaReset = await call(BACKEND, '/api/settings/user/quota.backtest.daily',
      { method: 'DELETE' })
    const catalog = await call(BACKEND, '/api/factors')
    const gone = !(catalog.json?.factors || []).some((f) => f.id.endsWith(`_${CUSTOM_ID}`))
    const candidates = await call(BACKEND, '/api/backtest/candidates')
    const noCandidate = !(candidates.json?.items || []).some((c) => String(c.name).startsWith('e2e_candidate_'))
    const regs = await call(BACKEND, '/api/track/registrations')
    const noReg = (regs.json?.data || []).length === 0
    if (delFactor.json?.ok === true && gone && noCandidate && noReg) {
      pass('16 探针清理：自定义因子 DELETE ?force=true → 目录无残留（复删 404 属主语义）'
        + ' + candidates/注册无 e2e 残留 + 配额 USER 覆盖恢复默认（库态零探针污染）',
        `delAgain=${delAgain.status} quotaReset=${quotaReset.status}`)
    } else {
      fail('16 探针清理', `delFactor=${delFactor.status}/${JSON.stringify(delFactor.json)}`
        + ` gone=${gone} delAgain=${delAgain.status} noCandidate=${noCandidate} noReg=${noReg}`)
    }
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
