# API 契约文档 v1（TSP 兼容层对照物）

- **版本**: v1
- **日期**: 2026-09-06
- **来源基线**: vendored 前端 `external/tick-stock-panel`，subtree --squash 自上游 shy3130/tick-stock-panel @ commit `e9359c4f`（见 docs/upstream/upstream-lock.yaml，ADR-0002 Tier B）
- **提取文件**（全部位于 `external/tick-stock-panel/frontend/src/lib/`）:
  - `api.ts`（主 API 客户端，3741 行，统一 `api` 对象出口）
  - `backtestTask.ts`、`miningTask.ts`、`optimizerTask.ts`、`walkforwardTask.ts`（SSE 任务流）
  - `useQuoteStream.ts`（全局实时 SSE）
  - `minuteBatchIncremental.ts`、`reviewStore.ts`（仅复用 `api.ts` 方法，无独立端点）
- **提取方法**: 人工通读 + `grep` 检索 `request<`、`request(`、`fetch(`、`new EventSource(` 全部调用点，逐条转写源 TS 类型。未发明任何字段；响应类型在源码中为 `any`/`unknown` 的，如实标注。
- **用途**: 10/12/19 号票（TSP 兼容控制器实现与验收）的对照物。本文是参考文档，不含实现建议。

**里程碑标注约定**（每个端点条目后的内联标签）:

| 标签 | 含义 |
|---|---|
| [M1] | M1 数据层子集：K线/行情/分时/intraday/分钟/实时 SSE/认证相关 |
| [M2] | screener 选股 / 策略引擎 / 指标（自定义信号等） |
| [M3] | 监控 / 告警 / 推送 |
| [M4] | 回测 / 因子 / 挖掘 / 优化 / walk-forward |
| [M5] | AI 报告（财务/个股/复盘/轮动分析、AI 策略生成） |
| [M6+] / [later] | 其他（regime、ext-data、pipeline、财务数据面、数据管理等） |

---

## 1. 调用约定

### 1.1 Base URL

- 前端请求 helper 中 `const BASE = ''` —— 所有路径为**相对路径**，同源请求。
- Dev: Vite 按启动脚本解析出的 `BACKEND_HOST`/`BACKEND_PORT` 将 `/api` 代理到后端。
- Prod: 同源（FastAPI 托管前端 dist）。
- 后端为 FastAPI（错误体含 `detail` 字段，422 校验错误为 `[{type, loc, msg, input}, ...]` 数组）。

### 1.2 请求封装（`api.ts` 内部 `request<T>`）

```ts
async function request<T>(path: string, init?: RequestOptions): Promise<T>
// RequestOptions = RequestInit & { quiet?: boolean }  // quiet=true 时不弹错误 toast
```

- 非 FormData 请求自动加 `Content-Type: application/json`；FormData（文件上传）不加。
- **无统一响应信封**：`res.ok` 时直接 `res.json() as T`（各端点返回裸 JSON 对象）。
- **错误信封**：非 2xx 时后端返回 JSON，前端读取 `j.detail ?? j.message`；FastAPI 422 数组拼接各 `msg`。`ApiError { message, status }`。
- 401（未登录/会话过期）不弹 toast，由全局认证拦截器（`main.tsx`，按错误消息含 `未登录`/`会话已过期`/`401` 判定）统一跳登录页。

**本仓（Java 后端）错误体补充约定**（M92/M94，与上段 FastAPI 口径并存）：

| 错误来源 | 状态 | 体形状 |
|---|---|---|
| 业务错误（`BizException`） | 由 `ErrorHttpStatus` 注册表决定（未登记缺省 400） | `{success:false, errCode, errMessage, message, detail}` |
| 参数非法（形状不符，如 symbol 不是 thscode） | **400** | 同上，`errCode="PARAM-INVALID"`（M94：控制器边界用 `Thscode.isValid` 显式校验后抛；此前领域层 IAE 冒到 500，语义错位——客户端会当服务端故障去重试/告警） |
| 未处理异常（程序缺陷） | 500 | `{timestamp, status, error, path}` —— **只这四个键**（M92：`ErrorDisclosureConfig` 白名单脱敏，堆栈/message/类名一律不外发） |

注意 `server.error.*` 的 yaml 配置在 devtools 存在时会被其
`DevToolsPropertyDefaultsPostProcessor` 覆写成 `include-stacktrace=always`，
所以脱敏必须落在代码层（`ErrorDisclosureConfig` 的 `ErrorAttributes` bean，
请求期求值）；yaml 段保留作无 devtools 部署的第二层。详见 checkpoint
补记一百七十。

### 1.3 鉴权

- 前端**不发送任何** `Authorization` / token / API-Key 请求头（数据源自身的 Key 由后端代理持有）。
- 访问认证为**密码 + 服务端会话**模型：`POST /api/auth/setup`（首次设密码）→ `POST /api/auth/login` → 会话标识由后端维持（前端无显式 header，推断为 Cookie session）→ `POST /api/auth/logout`。
- 会话过期任意接口返回 401 → 前端全局跳转登录页。

### 1.4 流式端点（两类，均独立于 `request<T>`）

1. **NDJSON over POST**（`fetch` + `ReadableStream` 按行解析，每行一个 JSON 对象）：
   `POST /api/financials/analyze`、`POST /api/stock-analysis/analyze`、`POST /api/market-recap/analyze`、`POST /api/rps/rotation-analyze`、`POST /api/strategies/build/stream`。
   行事件形状见对应端点条目；公共骨架 `{type:'meta'|'delta'|'error'|'done', ...}`。
2. **SSE (EventSource, GET)**：
   - `GET /api/intraday/stream` — 全局实时行情/告警推送（见 2.1）
   - `GET /api/backtest/strategy/stream` — 策略回测进度
   - `GET /api/backtest/optimize/stream` — 参数优化进度（未移植：TSP 普通优化器 stream/cancel 面未移植；本仓只移植 robust 族——`/api/backtest/optimize-robust/stream` SSE 在案。2026-11-16 定性勘误：此前误记「POST /api/backtest/optimize 同步制」，该同步端点并不存在）
   - `GET /api/backtest/walkforward/stream` — walk-forward 进度
   - `GET /api/backtest/mining/runs/{runId}/events` — 挖掘任务进度

---

## 2. 端点目录

### 2.1 实时 SSE（useQuoteStream.ts）[M1]

#### `GET /api/intraday/stream` [M1]

全局 EventSource（Layout 挂载一次，始终连接——监控告警不依赖实时行情开关）。事件：

| 事件名 | data | 说明 |
|---|---|---|
| `quotes_updated` | （无 data 消费） | 行情已更新；前端按 `sse_refresh_pages` 配置 invalidate 对应 query |
| `strategy_results_updated` | （无 data 消费） | 策略监控完成，刷新 screener 缓存 |
| `depth_updated` | （无 data 消费） | 五档封单修正完成 |
| `strategy_alert` | `{ alerts: StrategyAlertEvent[] }` | 监控告警推送 |
| `review_progress` | `{type:'meta'|'delta'|'error'|'done'|'retry', ...}`（与 `/api/market-recap/analyze` 行事件同构） | 定时复盘流式进度 |

```ts
interface StrategyAlertEvent {
  source: 'strategy' | 'depth'
  type: string
  strategy_id?: string
  symbol?: string
  name?: string | null
  message: string
  price?: number | null
  change_pct?: number | null
  signals?: string[]
  [key: string]: unknown   // ext 富化字段, 键为 "{configId}__{fieldName}"
}
```

断线行为：指数退避重连（base * 2^(n-1)，上限 60s），连续 3 次失败弹一次 toast。

---

### 2.2 认证与系统 [M1]

#### `GET /health` [M1]
- 响应: `{ status: string; version: string; mode: string }`

#### `GET /api/auth/status` [M1]
- 响应: `{ configured: boolean; authenticated: boolean }`

#### `POST /api/auth/setup` [M1]
- 请求体: `{ password: string }`
- 响应: `{ ok: boolean }`

#### `POST /api/auth/login` [M1]
- 请求体: `{ password: string }`
- 响应: `{ ok: boolean }`

#### `POST /api/auth/logout` [M1]
- 响应: `{ ok: boolean }`

#### `POST /api/auth/change-password` [M1]
- 请求体: `{ old_password: string; new_password: string }`
- 响应: `{ ok: boolean }`
- 语义: 验旧密码（BCrypt）→ 换新，并顺带清 `failed_attempts` / `locked_until`
  （被锁账号改密即解锁）。错误码 `AUTH-TSP-004`（新密码空）/ `AUTH-TSP-005`
  （用户不存在）/ `AUTH-TSP-006`（原密码不正确）。
- 消费方: 桌面端设置页 + 移动端「我的 → 账号安全」（M103 补齐——此前移动端无
  入口，手机丢失无法自行改密自救）。

---

### 2.3 K线 / 行情 / 分时 / 指数 [M1]

#### `GET /api/kline/daily` [M1]
- Query: `symbol: string`（必填）; `days: number`（默认 120）或 `start_date`+`end_date: string`（二选一）; `ext_columns?: string`（逗号分隔扩展字段）
- 响应:
```ts
interface KlineDailyResponse {
  symbol: string
  name?: string
  stock_info?: { name?: string; total_shares?: number; float_shares?: number; ext?: Record<string, unknown> }
  rows: KlineRow[]
  source?: string
}
interface KlineRow {
  symbol?: string; date: string; open: number; high: number; low: number; close: number
  volume?: number; change_pct?: number
  ma5?: number | null; ma20?: number | null; ma60?: number | null
  macd_dif?: number | null; macd_dea?: number | null; macd_hist?: number | null
  rsi_14?: number | null; vol_ratio_5d?: number | null
  /* M53 个股面专用（index/ETF 面不出——vendor 图表据此回退无标记）： */
  raw_high?: number; raw_low?: number; raw_close?: number
  limit_up_price?: number | null; limit_down_price?: number | null
  consecutive_limit_ups?: number; consecutive_limit_downs?: number
  signal_limit_up?: boolean; signal_limit_down?: boolean
  signal_broken_limit_up?: boolean; signal_limit_down_recovery?: boolean
  [key: string]: any
}
```
- [M53]（2026-11-21，tsp compute_limit_signals 投影回移）：**个股面** `rows` 附加
  未复权三价与判定价/信号列——`raw_high/raw_low/raw_close`（未复权原始价）、
  `limit_up_price`（生效涨停价 −0.005 交易所容差；无涨跌幅日/首行无昨收 → 键缺席）、
  `limit_down_price`（生效跌停价 +0.005）、`consecutive_limit_ups/downs`（与 enriched
  落盘计数同源 walk）、四信号布尔 `signal_limit_up/signal_limit_down/
  signal_broken_limit_up/signal_limit_down_recovery`（signal_seeds.py 种子条件精确
  镜像：炸板 = high 触涨停带而收未及；翘板 = low 触跌停带、收复且收阳）。
  **index/ETF 面不出这些键**（无涨跌幅口径，不伪造）——vendor StockDailyKChart
  板/炸/跌/翘标记与 watchlist 涨跌停价列即消费此块，键缺席时优雅回退无标记。
  判定价/信号与写侧连板计数同一参考价逻辑（除权日=前复权昨收 ÷ 当日复权比），
  同源不漂移。
- [M2] 票 M2-04：`rows` OHLC 为<b>前复权价</b>（无复权因子时等于原始价），并输出
  指标列：ma5/ma10/ma20/ma30/ma60、vol_ma5、vol_ratio_5d、change_pct、
  macd_dif/dea/hist、rsi_6/rsi_14/rsi_24、boll_upper/boll_lower、kdj_k/d/j、atr_14。
  取数路径：enriched 分区（kline_daily_enriched）覆盖完整时优先读 enriched，
  否则回退即时计算（adj_factor 前复权）；指标值两路径逐位一致。
  null/窗口不足的指标列<b>省略</b>（不补零）；预热：窗口前回看 120 分区
  （封顶于本地可用历史）。注意：enriched 路径的预热深度取决于 enriched
  分区自身的覆盖史——首次全量管道跑完后与回退路径逐位一致；灰度初期若
  enriched 分区短于窗口+回看，指标预热可能浅于回退路径（已知限制）。
- **资产三路路由（2026-11-14，checkpoint §三十六）**：按 `resolve_asset_type`
  目录判定（∈ instruments_etf → etf / ∈ instruments_index → index / 否则 stock，
  上游同名方法对偶；目录缺档 → stock 缺省 = 查询落空面不误路由）分流：**etf**
  → kline_etf_daily ∪ kline_etf_enriched 同构双路径（因子取 adj_factor_etf——
  §三十五 enriched 面直读，图表除权缺口消除）；**index** → 委托 /api/index/daily
  同一查询链（kline_index_daily + 指标现算复用，不另造第二套计算）；stock 现行为
  不变。`daily/latest`、`daily-batch` 同路由。

#### `GET /api/kline/daily/latest` [M1]
- Query: `symbol: string`
- 响应: `{ symbol: string; row: KlineRow | null; source: 'live' | 'none' }`

#### `POST /api/kline/daily-batch` [M1]
- 请求体: `{ symbols: string[]; days: number }`（days 默认 12）
- 响应: `{ data: Record<string, KlineRow[]> }`

#### `POST /api/kline/minute-batch` [M1]
- 请求体: `{ symbols: string[]; date?: string; prefer_local?: true; since?: string }`（`since` 增量：只回 `>= since` 的K，含形成中动态最后一根）
- 响应: `{ data: Record<string, MinuteKlineRow[]>; full_minute_local?: boolean; incremental?: boolean }`
```ts
interface MinuteKlineRow {
  datetime: string
  open: number | null   // 部分数据源无真实分钟 open, 为 null
  high: number; low: number; close: number
  volume: number | null; amount: number | null   // 未披露时为 null, 不补零
}
```

#### `GET /api/kline/instruments/search` [M1]
- Query: `q: string; limit: number`（默认 20）; `asset_types?: string`
- 响应: `{ results: { symbol: string; name: string; code: string; asset_type?: string }[] }`
- **asset_types 已落地（2026-11-14，checkpoint §三十六）**：目录含 ETF/指数全量
  （instruments_etf / instruments_index，asset_type 如实标注——自选搜索
  `asset_types=stock,etf` 可一并搜出 ETF）；缺省 `stock` 保持既有调用方行为
  （上游「默认只搜股票」同语义）；非法值白名单外剔除（全非法 → stock 缺省）。

#### `POST /api/kline/instruments/names` [M1]
- 请求体: `string[]`（裸 symbol 数组）
- 响应: `{ names: Record<string, string> }`

#### `GET /api/kline/minute` [M1]
- Query: `symbol: string`; `date?: string`; `live?: '1'`（传 1）
- 响应:
```ts
{
  symbol: string
  name?: string
  stock_info?: { name?: string; total_shares?: number; float_shares?: number }
  date: string | null
  rows: MinuteKlineRow[]
  source?: 'local' | 'live' | 'none'
  asset_type?: 'stock' | 'etf' | 'index'
  price_limit?: PriceLimitInfo | null
  prev_close?: number | null
}
interface PriceLimitInfo { rate: number; limit_up: number | null; limit_down: number | null; source: 'rule' | 'instrument' }
```

#### `GET /api/kline/minute-range` [M1]
- Query: `symbol: string; days: number`（默认 10）
- 响应:
```ts
{
  symbol: string; name?: string
  asset_type: 'stock' | 'etf' | 'index'
  requested_days: number
  sessions: MinuteKlineSession[]
  source: 'local' | 'none'
}
interface MinuteKlineSession { date: string; prev_close: number | null; rows: MinuteKlineRow[] }
```
- **ETF 分钟分表路由（2026-11-14，checkpoint §三十六）**：`minute` / `minute-range`
  / `minute-batch` / `minute-gaps 修复落盘` 按目录判定路由——etf symbol 读写
  kline_etf_minute 分表（上游 asset_type 拆表同语义），stock 现行为不变；目录缺档
  → 个股表（诚实缺目录）。上游无指数分钟表（复核 §三十六），指数 symbol 分钟面
  落空即终态。
- **读侧复权投影（2026-11-14，checkpoint §三十七）**：`minute` / `minute-range` /
  `minute-batch` 输出行按资产面因子前复权（上游 minute_adjust 投影层同构——事实层
  恒原始价 adjust=none，读时价格/amount × cum(D)/total，volume 不动，ratio=1
  当日/无事件短路）；落盘事实层不被改写；指数面无因子恒等。分钟缺口体检
  （minute-gaps）只看 (symbol, ts) 在位性，不受投影影响。

#### `GET /api/kline/minute-gaps` [M1]（分钟数据完整性体检，只读本地分区）
- Query: `symbols?: string`（逗号连接）; `dates?: string`（逗号连接）; `limit?: number`（默认 2000，上限 2000）
- 响应: `{ status, scanned_dates, scanned_symbols, complete_dates: string[], inactive_symbol_days, gaps: MinuteGapRow[], summary_by_date, truncated: boolean, limit: number }`
```ts
interface MinuteGapRow {
  symbol: string; date: string
  actual_bars: number; expected_bars: number; missing_bars: number
  first_time: string | null; last_time: string | null
}
```

#### `POST /api/kline/repair_minute_gaps` [M1]（缺口定向补拉，任务化）
- 体（二选一）: `{ targets: { symbol: string; date: string }[] }`（1..2000 条）或 legacy `{ symbols: string[] }`（1..2000 条，最近 10 天窗口）
- 响应: `{ status: 'started'; job_id: string }` —— 进度经 `GET /api/pipeline/jobs/{job_id}` 轮询
- 400 族（文案对齐上游）: `targets`/`symbols` 与对方并传或条数越界、标的空白、日期非 `YYYY-MM-DD` 或为未来日期、非股票标的（ETF/指数）
- 403: 当前档位无 `kline.minute.batch` 能力（分钟K为付费能力）
- 409: 已有数据任务正在运行
- 语义：源窗口外的历史缺口补不回来，以复查结果为准（不承诺补齐）

#### `POST /api/kline/sync` [M1]（按标的按需回补日线）
- Query: `symbol: string; days: number`（默认 250，范围 10..2000；越界 400）
- 响应: `{ symbol: string; rows_written: number }`（同步执行；key 走 SYSTEM 链 env → 凭证池 → free-api）

#### `GET /api/index/daily` [M1]
- Query: `symbol: string`; `days: number`（默认 120）或 `start_date`+`end_date`
- 响应: `{ symbol: string; name?: string; index_info?: IndexInstrument; rows: KlineRow[]; source?: string }`
```ts
interface IndexInstrument { symbol: string; name?: string | null; code?: string | null; asset_type?: 'index'; [key: string]: any }
```
  **本仓实现（checkpoint §三十三）**：kline_index_daily 直读 + 双族指标查询面现算
  （ma 族/MACD/RSI/BOLL/KDJ/ATR 逐列展开，null 省略——上游「读取后即时计算」同法；
  source=`parquet:kline_index_daily` 不冒充实时源；本地缺失时的上游 live fallback
  以 `sync_daily` 管道面承接，不臆造前台拉取）；name/index_info 来自
  instruments_index 目录（缺档 name=symbol、index_info={}）。

#### `GET /api/index/minute` [M1]
- Query: `symbol: string`; `date?: string`
- 响应: `{ symbol: string; name?: string; date: string | null; rows: MinuteKlineRow[]; source?: string }`

#### `GET /api/intraday/status` [M1]（行情轮询服务状态）
- 响应:
```ts
{
  enabled: boolean; running: boolean; paused?: boolean
  mode?: 'none' | 'watchlist' | 'full_market'
  realtime_allowed?: boolean
  interval_s: number; symbol_count: number
  watchlist_symbol_count?: number; index_symbol_count?: number; etf_symbol_count?: number
  quote_age_ms: number | null; is_trading_hours: boolean; is_polling_window?: boolean
  market_phase?: string
  final_sync_done?: boolean; final_sync_failed?: string | null
  last_fetch_ms: number | null
}
```

#### `POST /api/intraday/refresh` [M1]
- 响应: `{ status: string }`

#### `GET /api/intraday/indices` [M1]
- Query: `symbols?: string`（逗号连接）
- 响应: `{ rows: IndexQuote[]; count: number }`
```ts
interface IndexQuote {
  symbol: string; name?: string | null
  last_price?: number | null; close?: number | null; prev_close?: number | null
  change_pct?: number | null; change_amount?: number | null
  open?: number | null; high?: number | null; low?: number | null
  volume?: number | null; amount?: number | null; timestamp?: number | null
  [key: string]: any
}
```

#### `GET /api/settings/minute-refresh/status` [M1]（全量分钟落盘服务状态）
- 响应:
```ts
{
  available: boolean; enabled?: boolean; running?: boolean; healthy?: boolean
  provider?: string; provider_effective?: string; repair_only?: boolean
  interval_seconds?: number; capability_ok?: boolean; in_trading_hours?: boolean
  gate_reason?: string | null
  rounds?: number; last_round_at?: number | null; last_round_ms?: number | null
  last_rows?: number; last_symbols?: number; last_requests?: number
  next_round_at?: number | null; last_error?: string | null
}
```

#### `GET /api/capabilities` [M1]
- 响应:
```ts
interface CapabilitiesResponse { label: string; capabilities: Record<string, CapabilityLimits> }
interface CapabilityLimits { rpm: number | null; batch: number | null; subscribe: number | null }
```

#### `GET /api/data/version` [M1]
- 响应: `{ version: string }`

#### K线数据同步/维护任务 [later]
- `POST /api/kline/sync` — ✅ 已真做（见 §2.3 `POST /api/kline/sync`）
- `POST /api/kline/sync_minute` — 体: `{ days?: number; extend?: true }` → `{ status: string; job_id: string }` [later]
- `POST /api/kline/sync_minute_single` — 体: `{ symbol: string; days?: number }` → `{ status: string; symbol: string; rows: number }` [later]
- `POST /api/kline/clear_minute` — 体: `{ confirm: true }` → `{ status: string; removed: number }` [later]
- `POST /api/kline/extend_history` — 体: `{ value: number; unit: 'day'|'month'|'year' }` → `{ status: string; job_id: string }` [later]
- `POST /api/kline/repair_daily` — 体: `{ start_date: string }` → `{ status: string; job_id: string }` [later]
- `POST /api/kline/rebuild_enriched` — 无体 → `{ status: string; job_id: string }` [later]
- `POST /api/index/sync_instruments` — 无体 → `{ status: string; count: number }`（**已实现 checkpoint §三十三**：SH/SZ/BJ × type=index 免费通道 → instruments_index；无 symbol 行丢弃；**M30 修（补记一百零四）**：单所失败不再抹除该所目录行——upsert 全量覆写前回补失败所存量，count = 入库目录行数含存量保留）
- `POST /api/index/sync_daily` — Query: `days: number`(默认365, 范围30..5000) → `{ status: string; index_count: number; rows_written: number }`（**已实现 checkpoint §三十三**：instruments_index 全量、空表回退核心四只固定清单；klines.batch 区间拉取 → kline_index_daily upsert 幂等；无 kline.daily.batch 能力档 → 跳过 0 行不抛；盘后管道 index-daily-sync 步同源）
- **ETF enriched 链（2026-11-14，checkpoint §三十五）**：盘后管道新增
  etf-adjfactor-sync（tickflow ex_factors 单源 → adj_factor_etf/all.parquet，
  无 adj_factor 能力档跳过 0、分块失败保旧因子）与 etf-enriched-update
  （kline_etf_daily 全历史前复权重算 → kline_etf_enriched/date= 分区，无连板/ST
  面）两步——screener asset_type=etf 求值面（§2.5）与后续 ETF 看板票的数据底座。

---

### 2.4 自选 watchlist [M1]

```ts
interface WatchlistEntry {
  symbol: string; added_at: string
  note?: string; name?: string | null
  group_ids?: string[]   // 所属分组 id 列表; 空数组=未分组
  position_flag?: boolean // 标记持仓布尔位; 「持仓」页签由前端按此谓词过滤(非分组语义)
}
type WatchlistGroupColor = 'sky'|'blue'|'indigo'|'violet'|'fuchsia'|'rose'|'orange'|'amber'|'lime'|'emerald'|'teal'|'cyan'
interface WatchlistGroup { id: string; name: string; color: WatchlistGroupColor }
```

- `GET /api/watchlist` → `{ symbols: WatchlistEntry[] }` [M1]
- `POST /api/watchlist` — 体 `{ symbol: string; note: string; group_id: string | null }` → `{ symbols: WatchlistEntry[] }` [M1]
- `DELETE /api/watchlist`（清空）→ `{ removed: number }` [M1]
- `POST /api/watchlist/batch` — 体 `{ symbols: string[]; note: string; group_id: string | null; group_ids: string[] | null }` → `{ symbols: WatchlistEntry[]; added: number }` [M1]
- `DELETE /api/watchlist/{symbol}` → `{ symbols: WatchlistEntry[] }` [M1]
- `POST /api/watchlist/{symbol}/top` → `{ symbols: WatchlistEntry[] }` [M1]
- `PUT /api/watchlist/{symbol}/group` — 体 `{ group_id: string | null }` → `{ symbols: WatchlistEntry[] }` [M1]
- `PUT /api/watchlist/{symbol}/position` — 体 `{ position: boolean }` → `{ symbols: WatchlistEntry[] }`（标记持仓；不存在标的 404）
- `GET /api/watchlist/groups` → `{ groups: WatchlistGroup[] }` [M1]
- `POST /api/watchlist/groups` — 体 `{ name: string; color: WatchlistGroupColor }` → `{ groups: WatchlistGroup[]; group: WatchlistGroup }` [M1]
- `PUT /api/watchlist/groups/{groupId}` — 体 `{ name: string; color: WatchlistGroupColor }` → `{ groups: WatchlistGroup[] }` [M1]
- `PUT /api/watchlist/groups/reorder` — 体 `{ ordered_ids: string[] }` → `{ groups: WatchlistGroup[] }` [M1]
- `DELETE /api/watchlist/groups/{groupId}` → `{ groups: WatchlistGroup[]; symbols: WatchlistEntry[] }` [M1]
- `POST /api/watchlist/groups/{groupId}/clear` → `{ symbols: WatchlistEntry[] }` [M1]
- `POST /api/watchlist/groups/{groupId}/members/{symbol}` → `{ symbols: WatchlistEntry[] }` [M1]
- `DELETE /api/watchlist/groups/{groupId}/members/{symbol}` → `{ symbols: WatchlistEntry[] }` [M1]
- `GET /api/watchlist/quotes` → `{ quotes: Quote[] }` [M1]
```ts
interface Quote { symbol: string; price?: number; pct?: number; close?: number; change_pct?: number; [key: string]: any }
```
  **`quote_freshness` 行级自述（M148，2026-11-27，上游 `quote_freshness.py` 直移）**：
  每行附 `{data_date, quote_ts, checked_at, max_age_ms, state, message}`——判定只读
  不取数。`state` 判定次序（前者命中即返回）：`missing`（价格缺/非正）→ `unknown`
  （时间戳在未来 60s 外）→ `historical`（历史面/非交易日/未到 09:30）→ `stale`
  （数据日期早于今天）→ `unknown`（日期晚于今天）→ `historical`（日K补齐：见下）→
  `paused`/`disabled` → `unknown`（当日缺时间戳）→ `delayed`（超
  `max_age_ms = max(90s, 3×轮询间隔)`）→ `live`；非竞价时段回落 `historical`
  （休盘，参考时点取 11:30/15:00——上半场末/收盘，不因时间流逝误判延迟）。
  日线兜底行（`source: "daily"`）恒 `historical` 且 `quote_ts=null`（上游
  `prepared_daily` 同判：日期是今天也不是实时行情）。移动端只在非 live/historical
  时出徽标（延迟/过期琥珀，未开启/缺数据灰）。
- `GET /api/watchlist/enriched` — Query: `ext_columns?: string` → `{ rows: any[]; as_of: string | null; elapsed_ms: number }`（rows 为 any[]，源码未约束）[M2]
  **ext_columns 双通道（M140，2026-11-25）**：bar/估值列走既有白名单通道；
  `{config_id}.{field}` spec 走扩展表显示投影（输出键 `{config_id}__{field}` 双下划线，
  上游 parse_ext_columns 同形）——时序分区缺失回落最新分区、snapshot 表取整表最新值
  （display 轨刻意宽松，与评估面严格 PIT 双轨）；缺格 null 保留。未知列/spec → 400
  `WATCHLIST-007`；`@HH:MM` 盘中时点 spec 明确拒绝（不静默忽略）。
  **值类型（M145，2026-11-26）**：数值列落 `number`（存储为文本的数值也折成数值），
  **string 字段（概念/行业）落原字符串**——上游 `join` 后 `to_dicts()` 任意 dtype 直出；
  此前只走数值通道把 string 整列丢成 null。缺格/空白串落 `null` 但键恒在（列存在性
  稳定，消费方据键判有无）。移动端自选行投影消费此键面（`configId · fieldName` 标签）。
  - [M54]（2026-11-21，上游 51be43e95 回移）：**stock 行**附加 `limit_up_price` /
    `limit_down_price`（当日涨跌停判定价，交易所整数分半进位 ±0.005 容差烘焙——与
    daily 端点 M53 同一 `LimitStreakCalculator.signalRows` 单源 walk；ST 名称/上市日
    取 instruments 当前档；无昨收参考/无涨跌幅日 → null 保留，LEFT JOIN null 行同
    语义）。**ETF/index 行不出键**（与上游「仅股票」一致）；vendor watchlist 涨跌停
    价 builtin 列（默认隐藏）即消费此块。判定价列不随行四信号布尔（vendor 列定义
    即两列）。
- `GET /api/watchlist/ocr-status` → `{ provider: string; available: boolean }` [M6+]
- `POST /api/watchlist/import-image` — multipart FormData `file` → `WatchlistImportResult` [M6+]
- `POST /api/watchlist/import-csv` — multipart FormData `file` → `WatchlistImportResult` [M6+]
- `POST /api/watchlist/import-codes` — 体 `{ text: string }` → `WatchlistImportResult` [M6+]
```ts
interface WatchlistImportResult {
  provider: string; codes: string[]
  candidates: { code: string; symbol: string | null; name: string | null; matched: boolean; already_in_watchlist: boolean }[]
  matched_count: number; unmatched_count: number
}
```

---

### 2.5 Screener 选股 / 市场总览 [M2]

```ts
interface ScreenerResult { as_of: string; strategy: string | null; rows: any[]; total: number; elapsed_ms: number }
interface ScreenerResultSummary { total: number; as_of: string }
// run_preset 行（checkpoint §二十九 起）：builtin 策略行恒带 score:number ——
// META scoring 截面分 = 100 × Σ[(v−截面min)/截面range × w/Σw]（不变化截面 0.5、
// directions=low 翻转、任一评分字段缺档/非有限 → 该行 0 fail-closed）；行序按
// score 降序（稳定排序并列保持 symbol 升序）；单候选 → score=50。用户覆盖档
// scoring（scoring_replace=true 整体替换/否则合并）与 scoring_directions 生效。
// 评分未配置的策略（research_only 自带分除外）行不带 score 键、symbol 升序。
```

- `POST /api/screener/run_preset` — 体:
```ts
{ strategy_id: string; pool?: string[]; as_of: string | null; ext_columns: string | null
  asset_type: 'stock' | 'etf'; timeframe: '1d' | '1m' }
```
  → `ScreenerResult` [M2]
- `POST /api/screener/run` — 体:
```ts
{ conditions: string[]; order_by?: string; limit: number; pool?: string[]
  ext_columns: string | null; asset_type: 'stock' | 'etf' }
```
  → `ScreenerResult` [M2]
  **ext_ 扩展列条件/order_by（M140 真做，2026-11-25）**：conditions/order_by 可引用
  `ext_{config_id}_{field}` 合成列（时序表声明字段，中文字段名保留——上游
  ext_column_name 同消毒口径）。求值 = 严格 PIT 截面：扩展分区须<b>恰为</b> as_of
  （无前填无回落——上游 frame 路径 join on [symbol,_ext_date] 同口径），分区缺席
  或标的缺格 → NaN fail-closed 不命中，全列无值时结果标注
  `data_not_ready:["ext_data"]`；命中行按合成列名原键透出当日值（行里的值就是
  条件用的值）。未知扩展列 → 400 `SCREENER-008`（loud——静默 NaN 等于悄悄放宽
  条件）。snapshot 表不进评估面（回看即未来函数）。`ext_columns` 投影参数另见
  §2.12 显示投影。
- `POST /api/screener/run_all` — 体 `{ as_of: string | null; strategy_ids: string[] | null; asset_type: 'stock'|'etf'; timeframe: '1d'; summary_only: true }` → `{ as_of: string | null; results: Record<string, ScreenerResultSummary> }` [M2]
  （**批量含组合真做 2026-11-14，checkpoint §二十五**：strategy_ids null = 全部
  适用 builtin + 组合库全量（上游 engine.list_strategies 全量含 composite 同语义）；
  显式 ids 组合库先行解析、注册表兜底、未知 id fail-closed 400；组合与 builtin
  同一单策略超时纪律）
- **asset_type 求值资产面（2026-11-14，checkpoint §三十五）**：`'etf'` 已翻面可运行
  （此前 SCREENER-007 对非 stock 一律 400 的诚实缺位收口）。SCREENER-007 现为唯一
  归一门：stock|etf 之外（index 等）400；etf 求值路由独立 `kline_etf_enriched`
  分表（上游 ScreenerService `enriched_dirname(asset_type)` 同语义；数据链 =
  盘后管道 etf-daily-sync → etf-adjfactor-sync（tickflow ex_factors 单源 →
  adj_factor_etf）→ etf-enriched-update（全历史前复权重算））。ETF 无 A股连板/ST
  面（上游 compute_enriched(instruments=None) 同语义：连板列恒 0、streak 策略在
  etf 面自然 0 行非造数）。`/api/screener/strategies?asset_type=etf` 按 META
  asset_types 裁剪（上游 seeds 声明 `["stock","etf"]` 的 13 只；组合条目
  stock-only 不入）；run_all 默认集同裁剪（上游 `asset_type in meta.asset_types`
  同语义），显式 strategy_ids 宽容运行不设 capability 门（上游同——对 etf 面跑
  stock-only 策略 = 条件不可满足自然 0 行）。market-snapshot / limit-ladder
  保持股票面（连板梯队为 A股域语义）。
- `GET /api/screener/cached-summary` → `ScreenerCachedSummary` [M2]
```ts
interface ScreenerCachedSummary {
  as_of: string | null
  results: Record<string, ScreenerResultSummary>
  today_ever_counts: Record<string, number>
  updated_at: number | null
}
```
- `GET /api/screener/cached-result/{strategyId}` — Query: `ext_columns?: string` → `ScreenerCachedResult` [M2]
- `GET /api/screener/hit-stats` — Query: `strategy_id?: string` → `{ stats: HitStatRow[]; horizons: number[]; latest_settled_at: string | null; disclaimer: string }` [M16]
  命中回灌统计（V41 `screener_hit_evals`）：选股命中标的到期后按 1/3/5/10 交易日前向
  收益回灌，hit = 前向收益 > 0。**只呈现事实**——不含策略优劣评价，无自动校准/加权面
  （荐股红线）。`n` 为已结算样本数，样本少时前端须如实说明。
```ts
interface HitStatRow {
  strategy_key: string
  horizon: number          // 1 | 3 | 5 | 10
  n: number                // 已结算样本数（如实）
  hits: number
  misses: number
  hit_rate: number | null  // hits / n
  avg_ret_pct: number | null       // 前向收益均值（%）
  avg_excess_pct: number | null    // 同期上证超额均值（%）；指数缺分区时 null
}
```
- `POST /api/screener/hit-stats/settle` — Query: `as_of?: string` → `{ seeded: number; settled: number }` [M16]
  手动结算（seed 命中清单 → 推进 pending）。盘后管道步 `screener-hit-seed` /
  `screener-hit-settle` 亦自动执行。幂等：已 done 行不重算（前向收益固化即事实）。
```ts
interface ScreenerCachedResult {
  result: ScreenerResult | null
  today_ever_rows: Record<string, any> | null
  strategy_ids_by_symbol: Record<string, string[]>
  updated_at: number | null
}
```
- `GET /api/screener/cached` — Query: `ext_columns?: string` →
```ts
{ as_of: string | null
  results: Record<string, { total: number; as_of: string; rows: any[] }>
  today_ever_matched: Record<string, string[]> | null
  today_ever_rows: Record<string, Record<string, any>> | null
  updated_at: number | null }
```
  [M2]
- `GET /api/screener/market-snapshot` → `{ as_of: string | null; rows: MarketSnapshotRow[] }` [M2]
```ts
interface MarketSnapshotRow {
  symbol: string; name?: string | null; close?: number | null; change_pct?: number | null
  amount?: number | null; volume?: number | null; turnover_rate?: number | null; vol_ratio_5d?: number | null
  total_shares?: number | null; float_shares?: number | null
  market_cap?: number | null; float_market_cap?: number | null
  consecutive_limit_ups?: number | null
  [key: string]: any
}
```
- `GET /api/overview/market` — Query: `as_of?: string` → `OverviewMarket`（大对象，字段众多，完整形状见源 `api.ts` L416-452；含 `indices/breadth/amount/boards/limit/distribution/trend/activity/radar/emotion/top_gainers/top_losers/turnover_leaders/active_leaders/concept_rank/industry_rank`）[M2]
  - **`limit.broken` / `limit.seal_rate`（M129 起真算）**：`broken` = 当日 `raw_high` 触及涨停价而 `raw_close` 未收在涨停价的标的数；涨停价按 `PriceLimits.limitPrice(prevRef, pct, true) − 0.005` 计算，`prevRef` 由「前一分区前复权收 × 今日 raw_close/close」还原（除权参考价口径，常态退化为原始昨收）。`seal_rate = limit_up / (limit_up + broken) × 100`。**M129 之前这两个值是常量（`broken=0` → `seal_rate` 恒 100）**，与真实盘面无关；2026-11-20 实测同一数据面 `limit_up=30 / broken=14 / seal_rate=68.18%`。参考价不可得（首日/停牌缺口/价格非正）与上市初期无涨跌幅窗口内的标的不判定。
  - **`trend.new_high` / `trend.new_low`（M129 起真算）**：`close ≥ high_60d` / `close ≤ low_60d` 的家数，极值取**前复权 close** 的 60 行滚动极值（含当日），行数 < 60 → 不计数。同一数据面 2026-11-20 实测 `new_high=50 / new_low=4173`（此前恒 0）。
  - **`activity.vol_ratio` / `activity.high_vol_ratio`（M129 起真算）**：`vol_ratio` = 非空 `vol_ratio_5d`（今日量 ÷ 前 5 行均量）的算术均值，全缺时按上游口径回落 **1.0**（上游无数据分支默认值，非本站补零）；`high_vol_ratio` = `vol_ratio_5d ≥ 1.5` 的家数占 `breadth.total` 的**百分比**（与 `avg_turnover` 的「均值」语义不同，对齐上游 `high_vol_pct`）。2026-11-20 实测 `1.1960 / 14.82%`。
  - **仍无数据面、保持上游恒值的键**：`limit.failed`（上游同样恒 0）、`limit.fake_up`/`fake_down`（需 Pro+ 五档深度）、`activity.avg_turnover`/`high_turnover`（本部署 `turnover_rate` 全空，0/5545 有值）、`concept_rank`/`industry_rank`（空表 → `radar.mainline` 恒 50）。**这些 0 是「上游同口径」或「本部署真无该列」，不是 M129 遗漏**。
- `GET /api/screener/limit-ladder` — Query: `as_of?: string; ext_columns?: string; direction?: 'down'` → `LimitLadderResult` [M3]
```ts
interface LimitLadderResult {
  as_of: string
  prev_as_of?: string | null   // [M126] 本站扩展：as_of 之前最近的 enriched 分区（断板/晋级率基准面）；无更早分区 → null。**「昨日」只能取它**——按设备时钟推必错（M127：月末回绕出不存在的日子且可比 as_of 晚三天）
  tiers: { boards: number; count: number; stocks: LimitLadderStock[] }[]
  counts?: { up: number; down: number }
  counts_raw?: { up: number; down: number }   // 本站扩展：恒为本地连板计数基线（与官方口径可对账）
  source?: { up: 'official' | 'auction' | 'local'; down: 'local' }   // 本站扩展：各侧口径来源标注
  sealed_ready?: boolean; sealed_age?: number | null   // sealed_age 仅当日查询给出（历史 → null）
  sealed_counts?: { real: number; fake: number; pending: number }
  sealed_counts_up?: { real: number; fake: number; pending: number }
  sealed_counts_down?: { real: number; fake: number; pending: number }
  promotion?: PromotionRow[]   // [M17-P2/M25-P1] 连板晋级率：纯 enriched 本地口径（与 tiers 官方池口径独立，可能微小出入）；昨日侧无基准 → []（非 null）
}
interface PromotionRow {
  from: number                 // 昨日连板层（1=首板）
  yesterday: number            // 昨日 from 板数
  today: number                // 今日 from+1 板数
  rate: number | null          // today/yesterday 三位小数；yesterday=0 → null（分母缺不冒充 0%）
  promoted: PromotionMember[]  // [M25-P1] 该层昨日成员中今日晋级 from+1 板的（symbol 升序）
  broken: PromotionMember[]    // [M25-P1] 该层昨日成员中未晋级的断板名单（symbol 升序）
}
interface PromotionMember {
  symbol: string
  name: string | null          // 后端批量回填真名；标的维表缺名 → null（不造名）
}
interface LimitLadderStock {
  symbol: string; name?: string | null; close?: number | null; change_pct?: number | null
  consecutive_limit_ups?: number | null; consecutive_limit_downs?: number | null
  status?: 'limit_up' | 'broken' | 'failed' | 'limit_down' | 'recovery' | null
  sealed_status?: 'real' | 'fake' | 'pending' | null
  sealed_vol?: number | null; is_one_word?: boolean | null   // is_one_word 无本地 bar → null（不冒充 false）
}
```
- **`status=failed`（断板）以「当日 enriched 分区在位」为前提**（[M126]）：它的语义是
  「昨日 N 板、今日已被证伪」，证伪要靠当日本地 bar。`as_of` 无本地分区（节假日／未来日／
  当日分区未落盘）时不出 failed 行——旧实现此时拿**前一分区**的连板名单推 failed，等于给一个
  不存在的交易日编出「昨日 N 板今日全断」（实测 `as_of=2026-11-22` 周日返回三层 30 只全
  `failed`、`close` 全 null、`counts.up=0`）。上游 `screener.py` 对空 df 直接返回空 tiers，同义。
  官方池命中的 `limit_up`/`broken` 行是上游如实口径，仍照常保留。
- `GET /api/rps/rotation` — Query: `days?: number(7-30, 越界 400); kind?: 'concept'|'industry'(其余 400); level?: 1-3(仅 industry)` →
  `RpsRotationData { dates: string[]; columns: Record<string, [string, number][]>; concept_count: number }`。
  **真做（2026-11-14，RPS-501）**：`RpsRotationExe`（上游 rps_rotation.py 直移）——成分映射来自 ext-data 配置行
  （`_dimension_field` 口径：字段 name/label 含 概念/concept/theme=概念、行业/industry/sector=行业；成员标签按
  `_DIMENSION_SEP` 分隔拆分，无连字符——行业路径靠 "-" 分层）；个股涨跌幅由 enriched 逐分区前复权 close 相邻相除
  （起点前一分区做前收盘种子）；每列各自降序、dates 最新最前、行业 level 拆分取段（段数不足取末段）。
  无维度配置/enriched → **诚实空形**（dates/columns 空 + concept_count=0），不报错——上游同语义

#### 盘中板块切换 [M6+]（SECTOR-501 真做 2026-11-14）
- `GET /api/sector-rotation` — Query: `kind?: 'concept'|'industry'; flow?: string(资金流扩展列 表id.列名);
  top?: number(5-100, 缺省 30); bucket?: 1|5|15(缺省 5, 其余 400); series_names?: JSON 字符串数组(自定义展示板块 ≤20,
  非法 400); exclude_sectors?: JSON 字符串数组(空数组=关闭名称过滤, 缺省=内置属性板块名单); auto_rows?: 1-20(缺省 10);
  sort_by?: activity|score|pct|rank_change|momentum|flow(其余 400)` →
  `{ status:'ok'|'no_data'|'empty', date, kind, basis, flow_field, flow_available, bucket_minutes, member_count,
  default_exclude_sectors, max_auto_members, as_of, timeline[{time,rotation,leader,leader_pct,market_pct,cross_up,cross_down}],
  cross_events[{time,name,dir,pct}](末 120 条倒序), sectors[{name,pct_now,pct_prev,rank_now,rank_prev,rank_change,flow,
  score,n_members,n_members_with_bars}](按 score 降序截 top), series{buckets,sectors,matrix}, universe[{name,pct_now,
  activity,n_members,n_members_with_bars,excluded}] }`。
  `SectorRotationExe`（上游 sector_rotation.py 直移）：全市场分钟K按分钟桶聚合到板块（每股桶内均值/成交额桶合计 →
  板块等权均值）；ref 前一日K收盘优先 → 当日首根分钟 close 兜底；|pct|>0.30（+1e-9 容差）脏点剔除不钳制（GH #473）；
  rotation=领涨前 10 梯队与 60 交易分钟前（午休不计）交叠率互补；cross=板块涨幅 0 轴翻转计数；综合分=涨幅 min-max
  归一 ×0.5 + 资金流归一 ×0.5（扩展列不可用退化纯涨幅）；momentum 排序 TopN 对半取样（走强组+走弱组）；
  自动榜排除名单（融资融券/指数成分/持仓/事件类标签桶，上游逐字）+ 成员数上限 300。无分钟分区/维度映射/成分行情 →
  明确 no_data/empty 状态与原因，不静默。进程缓存 30s TTL。

---

### 2.6 策略引擎 / 自定义信号 [M2]

```ts
interface StrategyDetail {
  id: string; name: string; description: string; tags: string[]
  source: 'builtin' | 'custom' | 'ai' | 'composite'
  execution_backend: 'polars_expr' | 'matrix_native' | 'python_history_legacy' | 'composite' | 'minute_filter'
  asset_types: string[]; timeframes: string[]; version: string
  basic_filter: Record<string, any>
  params: StrategyParamDef[]
  params_defaults: Record<string, any>
  scoring: Record<string, number>
  scoring_directions: Record<string, 'high' | 'low'>
  entry_signals: string[]; exit_signals: string[]
  minute_exit_trigger_supported_signals: string[]
  stop_loss: number | null; take_profit: number | null
  trailing_stop: number | null; trailing_take_profit_activate: number | null; trailing_take_profit_drawdown: number | null
  max_hold_days: number | null; display_limit?: number
  order_by: string; descending: boolean; limit: number
  composite_children?: { id: string; name: string; source: string; weight: number }[] | null
}
interface StrategyParamDef { id: string; label: string; type: 'float'|'int'|'select'|'bool'; default: number|string|boolean; min?: number; max?: number; step?: number; options?: string[] }
interface StrategyLoadError { file: string; error: string }
```

- `GET /api/strategies` — Query: `asset_type?: 'stock'|'etf'|'index'; timeframe?: '1d'|'1m'`（不传=不过滤周期）→ `{ strategies: StrategyDetail[]; load_errors?: StrategyLoadError[] }` [M2]
- `GET /api/strategies/{id}` → `StrategyDetail`（路径参数源码未 encode）[M2]
- `DELETE /api/strategies/{strategyId}` → `{ ok: boolean }` [M2]
  （**组合删除真做 2026-11-14，checkpoint §二十四**：组合 id → 组合库删除，
  被其他组合引用 409 fail-closed（上游 find_dependents 同语义）；内置策略不可删
  400；未知 id 400；幂等删除缺席 false 不抛——守护 50 上限 fail-closed 提示
  清理自此有清理手段）
- `GET /api/strategies/{id}/source` → `{ code: string; source: string }` [M2]
- `POST /api/strategies/run` — 体 `{ strategy_id: string; params?: Record<string,any>; as_of: string | null; pool?: string[] }` → `ScreenerResult` [M2]
- `POST /api/strategies/run-all` — 体 `{ as_of: string | null }` → `{ as_of: string | null; results: Record<string, { total: number; as_of: string }> }` [M2]
- `POST /api/strategies/config` — 体 `{ strategy_id: string; overrides: Record<string,any> }` → `{ ok: boolean }` [M2]
  （**持久化真做 2026-11-14，checkpoint §二十七，撤 M2 A5 shim**：per-user 覆盖档落盘（`user_data/strategy_overrides/{userId}/{id}.json`）；POST=全量覆盖写、PATCH=读-改-写增量、DELETE=幂等重置；detail/目录投影 merge name/description/basic_filter/params default；运行链 params merge（schema 校验 fail-closed）；scoring 等族落盘不消费（诚实边界））
- `PATCH /api/strategies/config` — 体同上 → `{ ok: boolean }` [M2]
- `DELETE /api/strategies/config/{strategyId}` → `{ ok: boolean }` [M2]
- `POST /api/strategies/reload` → `{ ok: boolean; count: number }` [M2]
- `POST /api/strategies/build` — 体 `{ step: 1|2; name?; description?; direction?; rules?; strategy_id?; current_code?; instruction? }` →
  `{ name, conditions, note }`（声明式信号定义）。**真做（2026-11-14，STRATEGY-501 信号级）**：上游产 Python 策略源码走
  sidecar 沙箱编译；本仓无 Python 执行面——产物是声明式信号定义（白名单校验：行情 6 字段 × 7 操作符含 cross_up/cross_down，
  偏移 0-60，≤8 条），保存走信号库 POST /api/custom-signals（落盘即编译生效——通过校验的定义必有验证手段）。
  step1: name/description/direction/rules → 完整定义；step2: current_code + instruction → 修改后定义。无效 step 400
  （STRATEGY-002）；AI 未配置 400（AI-001）；LLM 返回非 JSON/白名单越界 400（SIGNAL-AI-002）
- `POST /api/strategies/build/stream` — 体同上；**NDJSON 流**，行事件:
```ts
type StrategyBuildStreamEvent =
  | { type: 'meta'; strategy_id?: string; step?: number }
  | { type: 'delta'; content: string }
  | ({ type: 'result' } & StrategyBuildResult)
  | { type: 'error'; message: string }
```
  [M2]（真做 2026-11-14：result = {name, conditions, note}；meta 先于 AI 配置闸发——上游同序；error 终态无 result）
- `POST /api/strategies/code/validate` — 体 `{ code: string; strategy_id?: string; name?: string; description?: string }` → `StrategyBuildResult` [M2]
- `POST /api/strategies/code/save` — 体:
```ts
{ strategy_id: string; code: string; target_source: 'ai'|'custom'; mode: 'create'|'update'
  name?: string; description?: string }
```
  → `StrategyCodeSaveResult { ok: boolean; strategy_id: string; source: 'ai'|'custom'|'composite'; path: string; meta: Record<string,any> }` [M2]
- `POST /api/strategies/composite/save` — 体:
```ts
{ strategy_id: string; name: string; description?: string
  children: { strategy_id: string; weight: number }[]
  merge_mode: 'union' | 'intersect'; min_confirm?: number; mode: 'create'|'update' }
```
  → `StrategyCodeSaveResult` [M2]
- `POST /api/strategies/ai/save` — 体 `{ strategy_id: string; code: string; name: string; description: string }` → `{ ok: boolean; path: string }` [M5]

#### 自定义信号 [M2]
```ts
interface CustomSignalCondition { left: string; op: string; right: string; leftDays?: number; rightDays?: number }
interface CustomSignal { id: string; name: string; kind: 'entry'|'exit'|'both'; conditions: CustomSignalCondition[]; enabled: boolean
  archived?: boolean; archived_at?: string | null; created_at?: string | null }
```
- `GET /api/custom-signals` → `{ signals: CustomSignal[] }`（`created_at` 倒序） [M2]
- `GET /api/custom-signals/options` → `CustomSignalOptions`:
```ts
{ fields: { key: string; label: string }[]
  groups?: { key: string; label: string; fields: { key: string; label: string }[] }[]
  maxDays?: number; operators: string[]
  kinds: { key: string; label: string }[] }
```
- `POST /api/custom-signals` — 体 `CustomSignal` → `{ ok: boolean; signal: CustomSignal }` [M2]
  - **服务端裁决两字段**（上游 `save_signal` 口径）：`created_at` 载荷缺失时沿用盘上值、
    新建才补写（时间不漂移）；`archived` 载荷缺失（null）时**保留盘上值**——固定 id
    upsert（`AddFactorSignalDialog` 的 `f_{factor}`）不会把已归档信号静默复活。
    显式携带则按携带值裁决，归档写 `archived_at`、恢复置 null。
- `POST /api/custom-signals/{id}/archive` / `/unarchive` → `{ ok: boolean; signal: CustomSignal }`
  （可逆标记位，不影响编译注入；未知 id → 404） [M2]
- `DELETE /api/custom-signals/{id}` → `{ ok: boolean }` [M2]
- `POST /api/custom-signals/ai/generate` — 体 `{ description: string }` → `{ name: string; conditions: CustomSignalCondition[] }` [M5]。
  **真做（2026-11-14，STRATEGY-501 信号级）**：`SignalGenerateExe`（上游 custom_signals_ai.py 直移）——白名单提示词
  （options 面同源）→ LLM → 三级 JSON 容错提取（整段/围栏/花括号平衡块 + 尾垃圾/尾逗号修复）→ 归一化（数值右值
  字符串化、裸字段补 field: 前缀、偏移缺省 0）→ 白名单校验闸门；**不落盘**（回填表单，用户确认走常规 save）。
  空描述/超 500 字 400；AI 未配置 400（AI-001）

#### AI 状态 [M5]
- `GET /api/strategies/ai/status` → `{ configured: boolean; has_key: boolean; has_model: boolean; provider?: string }` [M5]
- `POST /api/strategies/ai/test` → `{ ok: boolean; error?: string; model?: string; response?: string; usage?: { prompt: number; completion: number } }` [M5]
- `POST /api/strategies/ai/iterate` — 体 `{ name?; description?; direction?; rules?; execution_backend?; max_rounds? }` →
```ts
interface AiIterateRound { round: number; stats: Record<string, number> | null
  backtest_error?: string | null; change_summary: string }
interface AiIterateResult { draft_strategy_id: string; rounds: AiIterateRound[]
  final_code: string; final_meta: Record<string, any> }
```
  [M5]（**真做 2026-11-14，checkpoint §二十三**：上游 ai_iterator.py 有界闭环声明式适配——
  「生成→回测证据→诊断→修改」，验证步走 csg_ 求值面真回测（单 entry 全市场面板，缺省 180 日窗），
  rounds 证据即前端四列统计表。产物 `ai_{8hex}` 草稿落信号库（enabled=false + research_only=true，
  不自动上线，启用由人拍板）。`execution_backend` 收下不用（声明式面无 Python 后端语义）；
  `final_code` = 声明式 JSON 文本（非 Python 源码）。收敛判据 = 改进版与当前定义归一化相等；
  改进版校验失败/回测失败记轮次证据不中断；轮次耗尽且末轮有改动补「最终版回测」末行。
  无效轮次 400（STRATEGY-002，先于 AI 闸）；AI 未配置 400（AI-001）；初始生成失败 400（STRATEGY-002）；
  配额闸 429 如实上抛不降级为证据）

#### 设置中心 · AI 连通性测试 [M10b]
- `GET /api/settings/ai` → 当前 env 驱动的配置态（`ai_configured` / `ai_model` / `ai_api_key_masked` …）
- `POST /api/settings/ai` / `DELETE /api/settings/ai` → env 驱动部署不支持界面覆写（如实 400）
- `POST /api/settings/ai/test` — 体 `{ api_key?: string; base_url?: string; model?: string }`
  → `{ ok: boolean; model?: string; response?: string; error?: string; error_type?: string; applied: boolean; note: string }`
  - **草稿探测，不保存任何配置**（上游 `probe_ai_config` 对偶）；表单值为空时回落 env
  - 失败仍 **200 + `ok=false`**（前端内联展示在测试徽章，不触发全局 toast）
  - `applied` 恒 `false` + `note` 说明「测试仅验证连通性，保存改动不会生效」——本仓 AI
    由 `.env` 管理，缺这句用户会误以为测试成功等于配置改好

#### AI 对话助手（`custom/assistant` 扩展）[M10b]
```ts
interface AssistantStatus { configured: boolean; provider: string; model: string; supports_tools: boolean }
interface QuickSuggest { id: string; group?: string; label: string; prompt: string }
interface AssistantSession { id: string; title: string; createdAt: number; messages: ChatMessage[] }
```
- `GET /api/custom/assistant/status` → `AssistantStatus`
  （`supports_tools` 与 `configured` 同值：本仓只接 OpenAI 兼容模型，能配置即支持工具调用）
- `GET /api/custom/assistant/suggests` → `{ suggests: QuickSuggest[] }`
- `POST /api/custom/assistant/chat` — 体 `{ messages: {role:'user'|'assistant'; content: string; reasoning_content?: string; reasoning_context?: string}[]; context?: {page?: string; symbol?: string} }`
  → **`application/x-ndjson` 流**（每行一个 JSON，空闲 15 秒插 `{"type":"ping"}`）
- `GET /api/custom/assistant/sessions` → `{ sessions: AssistantSession[]; activeId: string }`
- `PUT /api/custom/assistant/sessions` — 体 `{ sessions: AssistantSession[]; activeId: string }` → `{ ok: boolean; sessions: number }`
- `POST /api/custom/assistant/actions/{call_id}/decision` — 体 `{ approve: boolean }` → `{ ok: boolean; call_id: string; decision: 'approved'|'denied' }`（未知/已过期 → **404**）

**NDJSON 事件（`/chat` 流，全部 snake_case）**：
| type | 字段 | 说明 |
|---|---|---|
| `notice` | `message` | 历史截断等提示 |
| `tool_call` | `call_id` `name` `args` | 工具调用开始（前端足迹卡） |
| `tool_result` | `call_id` `name` `ok` `summary` `elapsed_ms` `charts?` | 工具结果（`summary` 一行摘要，不回传原始 JSON）；`charts` 见 M56（get_stock_daily 附日K / get_stock_quote 单标的附分时） |
| `action_confirm` | `call_id` `name` `label` `risk` `expires_in` | 写操作确认卡（等 decision 端点唤醒，超时 120s 视为拒绝） |
| `rounds_confirm` | `call_id` `reached` `expires_in` | 连续 N 轮工具调用的检查点（「继续/停止」） |
| `delta` | `content` | 正文增量（可多次）——**真流式（M146）**：模型每投递一个 chunk 即转发，不整轮缓冲 |
| `assistant_context` | `reasoning_content` `reasoning_context` | 隐藏的模型上下文（随正文持久化，后续提问回传） |
| `error` | `kind` `message` `hint?` | `kind ∈ no_key/provider/input_too_long/model/timeout/network` |
| `done` | — | 本轮结束（含失败）——前端靠它收敛残留确认卡 |
| `ping` | — | 空闲心跳（前端静默忽略） |

**`tool_result.charts` 附图契约（M56，2026-11-21，上游 tools.py `_daily_kline_chart_payload`/`_intraday_chart_payload` 回移）**：
- `{"kind":"daily_kline","symbol","name?","points":[[date,open,high,low,close,volume],…]≤120}` —— `get_stock_daily` 结果行 ≥2 根才附；date/open/close 缺失行跳过，volume 缺失 null 保留（不补零）；
- `{"kind":"intraday","symbol","name?","points":[["HH:mm",close,volume],…]≤240,"prev_close"?}` —— `get_stock_quote` **单标的**查询才附（批量不附，上游同式）；volume 缺失 0.0 占位（分时量面积图元几何，上游同式；分钟行情端点仍 null 保留）；本地无分时/查询失败不附不阻断；
- 消费面：vendor 助手 DailyChartCard 自动渲染；移动端助手页仅足迹卡无图渲染面（不出错，键被忽略）。

> **命名分域**：`/chat` 事件用 snake_case，`/sessions` 载荷用 **camelCase**（`activeId` /
> `createdAt`）——因为前端 `client.ts`（手写 NDJSON 解析）与 `store.ts`（localStorage 同形）
> 来源不同。混用会静默失效：`activeId` 按 snake 读 → 活跃会话丢失（不报错）。

#### AI 研究会话 SSE 事件流（M158）

- `GET /api/ai/research/sessions/{id}/events` — 登录用户只能读取本人会话；SSE 注释心跳不产生业务事件。
- 请求头 `Last-Event-ID` 缺省/空值按 `0`（首连全量回放）；只接受非负十进制整数，负数、带符号/空白/非整数、溢出或超过该会话已产生事件数均在开流前返回 400。
- 每个缓冲事件输出真实 `id: <sequence>`、`event: <name>` 与 JSON `data:`；sequence 从 1 单调递增。重连仅回放 `id > Last-Event-ID` 的事件。终态 `done/error` 的原始事件及 ID 保留；游标等于终态 ID 时不重复事件并立即收流。运行时缺席（服务重启/过期）输出 `error` 终态，历史从会话详情 GET 回看。
- 事件名：`text_start`、`text_delta`、`thinking_delta`、`tool_call`、`tool_result_delta`、`tool_result`、`confirm_required`、`done`、`error`；每帧 data shape 以对应事件字段为准。该端点启用 wire IDs；Mining/Guardian 等共用 SSE 泵端点仍按各自契约处理，不因本端点接入而全局改变 wire。
- ID 在**会话内跨所有轮次**单调递增。HITL 确认续轮保持同一事件缓冲与序号；旧轮 `done` 仅为历史事件，不会终止新轮连接。当前轮终态按最新一条 `done/error` 标记，重连的 `Last-Event-ID` 只决定回放位置。

---

### 2.7 监控 / 告警 / 推送 [M3]

```ts
interface MonitorCondition { field: string; op: string; value?: number | null }   // op: truth | > >= < <= == !=
interface MonitorRule {
  id: string; name: string; enabled: boolean
  type: 'strategy' | 'signal' | 'price' | 'market' | 'ladder' | 'sector' | 'abnormal' | 'volume_delta' | 'date'
  asset_type?: 'stock' | 'etf' | 'index'
  scope: 'symbols' | 'all' | 'sector' | 'watchlist_group'
  symbols: string[]
  group_id?: string | null
  sector?: string | null; sector_kind?: 'index' | 'concept' | 'industry' | null
  sector_targets?: SectorMonitorTarget[]      // 形状见源 api.ts L816-828
  sector_trigger?: 'change_pct' | 'momentum'
  threshold_pct?: number
  window_minutes?: 1 | 3 | 5 | 10 | 15
  abnormal_window?: 'any' | '3d' | '10d' | '30d'
  strategy_id?: string | null
  direction: 'entry' | 'exit' | 'both' | 'up' | 'down'
  notify_events?: ('buy_signal' | 'sell_signal' | 'pool_entry' | 'pool_exit')[]
  score_min?: number | null; score_max?: number | null
  conditions: MonitorCondition[]; logic: 'and' | 'or'
  cooldown_seconds: number; severity: 'info' | 'warn' | 'critical'
  message: string
  webhook_url?: string; webhook_enabled?: boolean
  webhook_channels?: string[]     // feishu | wecom | custom | email
  created_at?: string; runtime_warning?: string
  metric?: 'sealed_vol' | 'sealed_amount' | 'volume' | 'amount'
  threshold?: number; threshold_volume?: number; threshold_amount?: number
  basic_filter?: VDBasicFilter    // 见源 api.ts L951-959
  remind_date?: string | null; lead_days?: number; lot_id?: string
}
```

- `GET /api/monitor-rules` → `{ rules: MonitorRule[] }` [M3]
- `GET /api/monitor-rules/options` → `MonitorRuleOptions`（形状见源 api.ts L961-978；含 `threshold_fields/builtin_signals/custom_signals/operators/types/scopes/logics/severities/directions/intraday_signal_support/sector_targets`）[M3]
  （**信号选项接线真做 2026-11-14，checkpoint §二十六**：builtin_signals = registry 可求值策略（research_only 除外，key=`signal_<id>`、label=策略名）；custom_signals = 当前用户信号库 `enabled != false`（key=`csg_<id>`、label=信号名，禁用/ai/iterate 草稿不出选项）。key 即引擎 truth 求值字段名——options 能选出的字段保存后必可达（同源不变量））
- `POST /api/monitor-rules` — 体 `MonitorRule` → `{ ok: boolean; rule: MonitorRule }` [M3]
- `DELETE /api/monitor-rules/{id}` → `{ ok: boolean }` [M3]
- `POST /api/monitor-rules/test-ladder`（Dev 调试，不落盘不推送）— <b>体: 完整 MonitorRule</b>（本站口径：对请求体中的单条 ladder 规则演练求值，TSP 无体遍历存量规则为单人自托管语义；非 ladder 类型/scope 非 symbols/all → 400）→ `{ ok: boolean; as_of: string; sealed_count: number; triggered: {...}[]; not_triggered: {...}[] }`（完整元素形状见源 api.ts L3366-3381）[M3]
- `POST /api/monitor-rules/trigger-ladder`（Dev 调试，真实触发）— 体同上（真实全链：落库+SSE 定向推送+MONITOR_HIT 路由外推；单请求命中上限 50；无命中 → 400）→ `{ ok: boolean; triggered: number; events: { symbol: string; name: string; message: string }[] }` [M3]
- `POST /api/monitor-rules/seed` → `{ ok: boolean; generated: number }` [M3]

#### 触发记录 alerts [M3]
```ts
interface AlertEvent {
  ts: number; rule_id?: string; rule_name?: string; source: string; type: string
  symbol?: string; name?: string | null; message: string
  price?: number | null; change_pct?: number | null; signals?: string[]; severity?: string
  strategy_id?: string; conditions?: MonitorCondition[]; logic?: 'and' | 'or'
  sector_kind?: string; sector_key?: string; sector_name?: string
  sector_source_field?: string; sector_value?: string; sector_level?: number | null
  window_change_pct?: number | null; coverage_ratio?: number
  valid_count?: number; total_count?: number; up_count?: number; down_count?: number
  leader?: { symbol?: string; name?: string; change_pct?: number } | null
  abnormal_window?: string; abnormal_value?: number; abnormal_threshold?: number; abnormal_closeness?: number
  [key: string]: unknown
}
```
- `GET /api/alerts` — Query: `days?: number; limit?: number; source?: string; type?: string; ext_columns?: string` → `{ alerts: AlertEvent[]; total: number }`（total=未过滤计数，TSP 同语义）[M3]
  **ext_columns 显示投影（M143，2026-11-25，上游 api/alerts.py 同语义）**：逗号分隔
  `configId.fieldName` → 每条告警附 `{configId}__{fieldName}` 键（与自选/天梯同形）；
  数值字段出 double、字符串字段（概念/行业）出原值。**display 轨**：上游 alerts 传
  `as_of=None` → 取最新分区（「当前值」语义——告警是历史记录，其 symbol 的扩展值本就
  无「当日」可言，故本面不进严格 PIT；严格 PIT 是评估/回测面纪律，见 §2.12）。
  坏 spec / 未知字段 / `@HH:MM` 时点 spec 静默跳过（上游 try/except pass 同语义，
  展示面失败不阻断主路径）；无 symbol 的批量变更事件不投影；缺值不落键
  （上游 `.get(sym)` 缺席为 None 同义）。
- `DELETE /api/alerts`（清空）→ `{ ok: boolean; cleared: number }` [M3]
- `DELETE /api/alerts/{ts}`（ts: number）→ `{ ok: boolean }` [M3]
- `POST /api/alerts/seed` — Query: `count: number; recent: boolean` → `{ ok: boolean; generated: number }` [M3]

#### 异动监控 [M3]
- `GET /api/abnormal/overview` — Query: `min_closeness: number`(默认0.5); `limit: number`(默认200) → `AbnormalOverview`（形状见源 api.ts L853-867）[M3]
- `GET /api/abnormal/intraday` — Query: `limit: number`(默认500) → `AbnormalIntradayPayload`（形状见源 api.ts L870-889）[M3]

#### 持仓提醒 lots [M3]
```ts
interface Lot { id: string; symbol: string; qty: number; cost_price: number; buy_date?: string | null
  target_pct: number; stop_pct: number; remind_date?: string | null; lead_days: number; created_at?: string }
```
- `GET /api/lots` → `{ lots: Lot[] }` [M3]
- `POST /api/lots` — 体 `Lot` → `{ ok: boolean; lot: Lot }` [M3]
- `DELETE /api/lots/{id}` → `{ ok: boolean }` [M3]

---

### 2.8 回测 / 因子 / 挖掘 / 优化 / walk-forward [M4]

#### 基础回测
- `GET /api/backtest/status` → `{ available: boolean; quota: { daily_limit, used_today, remaining, running }; panel_cache: { compute_count, hit_count, reuse_count, compute_millis, job_count } }`（本仓扩展：配额与面板缓存遥测面板）[M4]
- `POST /api/backtest/run` — 体:
```ts
{ symbols: string[]; entries: string[]; exits: string[]
  start?: string; end?: string; stop_loss_pct?: number; max_hold_days?: number
  matching?: 'close_t' | 'open_t+1'; asset_type?: 'stock' | 'etf' | 'index' }
```
  → `BacktestResult`（`{ run_id; config: any; stats: Record<string,any>; equity_curve: {date,value}[]; trades: any[]; per_symbol_stats: {symbol,total_return}[] }`；config/trades 源码为 `any`）。**本仓实现**：matrix 引擎重实现（不引 vectorbt），与策略回测共用 per-user 日配额（超限 429 `{detail}`）[M4]。**entries/exits 支持 `csg_{信号id}` 引用**（checkpoint §二十一）：经当前用户信号库白名单校验后逐窗口求值进掩码（kind entry/exit/both 决定列向；未知/损坏定义 → 400 fail-closed）；**csg_ 条件可引用扩展列（M142，校验域=求值域同扩）**：定义 `left`/`field:` 右值可写 `ext_{config_id}_{field}` 合成列（当日截面标量比较，cross/days>0 loud 拒），回测经 extLookup 缝取严格 PIT 截面值（分区恰为信号日），监控 truth 闭包同源取评估日截面
- **asset_type 求值资产面（2026-11-14，checkpoint §三十八）**：回测面收敛为
  `'stock' | 'etf'`（index → 400 不静默落个股表）；asset_type=etf →
  kline_etf_enriched 分表面板（上游 ScreenerService asset_type 路由同语义；
  面板缓存键含资产面；end 缺省最新交易日按面日历取）；策略路径
  （`/strategy/run`、SSE 流）与基础路径（`/run`）同路由。此前 asset_type 任意值
  静默落个股表的诚实缺位收口。
- **entry_filters 扩展数据入场过滤（M142，上游 entry_filtering.py 移植）**：
  `/run` 体与策略路径（体 `entry_filters` 嵌套对象 / stream Query `entry_filters`
  JSON 串，两形态归一进 job key 摘要）接受：
```ts
{ market: { table_id: string; field: string; op: '>'|'>='|'<'|'<='|'=='|'!='|'contains'
            value: string }[]   // ≤ 8 条，市场级表
  stocks: { ...同形 }[] }         // ≤ 16 条，个股级表
```
  **双通道 PIT 语义**：个股级规则在<b>决策日当日分区</b>取值（严格 PIT，缺席/缺格
  → fail-closed 不命中，上游 fill_null(False) 同口径）；市场级规则在<b>入场日
  上一交易日</b>分区取值（入场决策时唯一确定可得）——分区缺席/值缺失 <b>400
  loud</b>（「扩展表「X」缺少 Y 在 Z 入场前可用的市场数据」；静默 false = 悄悄
  整段清零入场，比报错更危险）。dtype 通道：float/int 字段走数值 op + 有限数值
  阈值；string 字段走 `== != contains`（概念/行业归属筛选）。**校验分工**：结构
  （op 集/条数/长度/未知键，上游 pydantic 同语义）在请求解析期 400；表存在性/
  market_level 通道匹配/字段声明/dtype-op 匹配/数值有限性在执行期装门 loud
  （基础路径同步 → 400，策略路径 → 任务终态 FAILED）。**约束**：仅 A 股日线
  （asset_type≠stock 或 minute_fill → 400「扩展回测过滤用于 A 股日线策略」）；
  snapshot 表不进回测（回看即未来函数）。响应 `config.entry_filters` 回显
  （未携带 null）。
- **overlay_filter 回测消费（M142，M138 登记缝翻面）**：策略路径逐策略解析用户
  覆盖档 `overlay_filter` → `EntryOverlay.allowsEntry` 逐 (日, 窗口) AND 进该策略
  entry 列（**只进 entry，exit 不动**——上游 strategy.py:1468「不影响已持仓卖出」
  同语义；composite 自身 overlay → 400「叠加条件不支持 composite 策略」，子策略
  overlay 各自生效）。扩展列条件与 csg_ 同白名单同值源（extLookup 缝）。

#### 策略回测（异步发起 + SSE）
- `POST /api/backtest/strategy/run` — 体:
```ts
{ strategy_id: string; symbols?: string[] | null; start?: string | null; end?: string | null
  params?: Record<string, any> | null; overrides?: Record<string, any> | null
  matching?: 'close_t' | 'open_t+1'
  entry_fill?: 'close_t' | 'open_t+1' | null
  exit_fill?: 'close_t' | 'open_t+1' | 'signal_next_minute' | null
  fees_pct?: number; commission_pct?: number; stamp_tax_pct?: number; slippage_bps?: number
  max_positions?: number; initial_capital?: number
  position_sizing?: 'equal' | 'score_weight' | 'policy'; asset_type?: 'stock' | 'etf' | 'index'; minute_fill?: boolean }
```
  **策略化仓位（position_sizing=policy + position_policy，M152 撤 M4 拒面）**：`position_policy` 取内置 id `vol_target`（波动率倒数权重，params `window` 日窗缺省 20，5–60 钳制）或 `drawdown`（组合回撤缩预算，params `max_drawdown` % 缺省 20、`floor_scale` 缺省 0.3，均按表单域钳制）；`position_policy_params` 为 JSON 对象（坏 JSON 400）。引擎在每个买入日以当日及以前的 ctx（候选 [symbol, score] 降序、近 60 日收益窗**截止入场信号日**、最近 50 笔已平仓快照、组合 cash/equity/drawdown/open_positions）调 compute → `normalize_result` 强校验（长度=候选数、全有限、和>0、budget_scale 钳 (0,1] 只缩不放）→ weights 进资金分配（单仓上限/现金/敞口钳制仍在）、budget_scale 缩当日总预算；compute 抛错/输出非法当日**回退等权**并计 `position_policy_fallback`。组合缺一/未知 id/`position_policy` 无 policy 档 → 400。**定义面偏差**：上游政策 = 用户 .py（设置页表单 + exec），本仓以 builtin 参数化注册表承接，用户自写 Python 政策不支持。
  **本仓实现为异步发起（偏离 TSP 同步契约，工单授权）**：→ `{ ok: true; run_id: string; job_key: string; status: 'running'|'done'|'error'[, result: StrategyBacktestResult][, error: string] }`（命中已完成任务直接回存 result）。**双 run_id 语义**：此处的 `run_id`/`job_key` = 全参数摘要 md5 前 12 位（job 标识）；done 负载内 `run_id` = 每次结果的 uuid 短码（TSP 同款）——两者不同源。超限 429 `{detail}` [M4]
  **面板 score 语义（checkpoint §三十）**：panel score 列 = META 截面评分逐日回灌（上游 MatrixStrategyPipeline 同链）——universe=当日 entry 命中集，`score = 100 × Σ[(v−截面min)/截面range × w/Σw]`（§2.5 run_preset 同式；不变化截面 0.5、directions=low 翻转、任一评分字段缺档/非有限 → 该行 0 fail-closed）；用户覆盖档 scoring/scoring_replace/scoring_directions 生效（上游 effective_scoring(meta, overrides) 同语义）。`score_min/score_max` 过滤、`score_weight` 仓位、逐笔 `entry_score` 由此获得真值（此前 builtin 策略恒 0 的诚实缺口收口）；组合子融合分子亦升级为真分排名。
  **分钟级精确成交（minute_fill / signal_next_minute，撤 M4 拒面）**：`minute_fill=true` 按当日分钟K细化成交价——有参考线（ma 剔除当根，当日开盘即已知）按分钟穿越成交（开盘已越线按开盘、盘中触线按线价、未穿越按收盘）、无参考线按 VWAP（Σamount/(Σvolume×100)）、无分钟数据诚实退日K口径；`exit_fill='signal_next_minute'` 仅 signal 理由出场生效：分钟收盘向下穿越触发线 → **下一分钟开盘**成交，未穿越/无下一分钟 → pending_exit + 次日开盘续卖（`sell_minute_trigger_fallback` 计数）。运行期闸门（TSP SSE error 同语义）：Pro+ 能力 `kline.minute.batch`（403）+ 本地分钟K覆盖回测起始日（400，消息指引先用「扩展分钟K历史」）；参数级校验：`signal_next_minute` 仅限 exit_fill 且须先开 `minute_fill=true`（400）。
- `GET /api/backtest/strategy/stream` — **SSE**；Query（全部可省略，params/overrides/regime_filter 为 JSON 字符串）:
  `strategy_id, symbols(逗号), start, end, matching, entry_fill, exit_fill, fees_pct, commission_pct, stamp_tax_pct, slippage_bps, max_positions, max_exposure_pct, initial_capital, position_sizing, params, overrides, mode('position'|'full'), holding_days, asset_type, minute_fill, regime_filter, entry_filters, filter_data_version` [M4][M142][M147]
  **`price_basis`（M147 显式拒绝 → M150 真语义）**：上游 `BacktestPriceBasis =
  qfq|hfq|dynamic`。`qfq`（缺省）与 **`hfq`（后复权）** 放行；`dynamic` → 400
  「需要交易所报价回放，本仓未支持」；其余值 → 400 `price_basis must be qfq or hfq`；
  携带非空 `snapshot` → 400「每日快照回测不在本仓支持范围」。
  - **hfq 口径（M150）**：面板 qfq 四价 × 标的 `total = ∏ 全部事件复权因子`（常数缩放，
    指标在缩放后的行上计算）；逐 bar 附 `cum_t = total × forwardFactor(t)`，**整手
    取整与成交金额回到交易所口径**（一手成本 = 面板价 ÷ cum_t × 100 × 成本系数，
    份额留在缩放空间 `lots×100/cum_t`，故「份额 × 面板价 = 交易所金额」恒等）；
    逐笔 `entry_price`/`exit_price` 亦回交易所口径展示。两口径在无分红送转窗口内
    收益率等价，差异出现在绝对价位面（整手/按价过滤/金额分位取整）。
  - **hfq × minute_fill（M151）**：分钟K是交易所（原始）口径——参考线除以 `cum_t`
    回交易所口径比对穿越，细化/触发价乘回 `cum_t` 落面板空间（上游 `_refill`/
    `_minute_trigger_price` 同式）；mode=full（independent）逐笔价/额同步回交易所
    口径（入场金额按入场 `cum_t` 折算、出场金额按 `shares/入场 cum_t × 面板出场价`，
    pnl 比率保持复权记账口径）。`snapshot` 一律 400。
  - **`filter_data_version`（M147）**：仅并入 job key（上游 `_make_job_key` 同字段位），
    不参与求值；cancel 侧按同一摘要重算，两端同形。params 回显含该键（未携带 null）。
  - 仅 strategy stream 支持 `Last-Event-ID`（缺省为 0；严格非负十进制整数，非法/溢出 400）。
    每个 `progress` 的 wire `id:` 是该任务历史中的稳定 1-based 序号；`done`/`error` 的 id 为
    progress 数 + 1。重连只回放 id 大于游标的 progress；游标等于终态 ID 表示终态已消费，
    服务端空关闭流；游标大于任务已产生的最大 ID 则连接前返回 400。相同参数任务共享
    历史序号与终态；optimize-robust/walkforward 没有历史注册表，不支持该续传契约。
  SSE 事件:
  - `progress` → data `BacktestProgress { day: number; total: number; date: string; equity: number }`
  - `done` → data `StrategyBacktestResult`
  - `error` → data `{ message?: string }`（后端主动推送的错误/取消）；无 data = 连接断开（前端有界重连，上限 5 次）
  - 预检：前端先 `fetch(url, {headers:{Accept:'text/event-stream'}})` 探测 4xx detail
- `POST /api/backtest/strategy/cancel` — 体 `{ qs: string }`（原样传回 stream 的查询串；后端按参数 hash 定位任务）[M4]
- `done` 负载 stats 追加键（M16-P1/P2，snake_case）：
```ts
interface BacktestStatsExt {
  exit_reason_stats?: { reason: string; count: number; win_rate: number | null
                        total_pnl_amount: number | null; avg_pnl_pct: number | null }[]
  max_consecutive_loss?: number | null
  period_returns?: { period: string; return_pct: number }[]      // period 形如 2026-01
  drawdown_segments?: { peak_date: string; trough_date: string
                        recovery_date: string | null; depth_pct: number | null }[]
  benchmark_metrics?: {                                          // 仅 portfolio 路径
    benchmark_return: number | null; excess_return: number | null
    beta: number | null; tracking_error: number | null
    information_ratio: number | null
    benchmark_coverage_days: number | null                       // 对齐日数（如实）
  }
}
```
  `benchmark_curve` 自 M16-P2 起为真数据（`kline_index_daily` 000001.SH，收盘原值
  不归一化，对齐上游 `_build_benchmark_curve`）。指数无数据/断档 → 空表 fail-open。
  `benchmark_metrics` 对齐日 < 20 时各指标 null、`benchmark_coverage_days` 如实。

#### 因子
- `GET /api/backtest/factor/columns` → `{ columns: { id: string; label: string; group: string; desc: string }[] }` [M4]
- `GET /api/factors` — Query: `asset_type?: 'stock'|'etf'` → `{ factors: FactorLibraryItem[] }`（形状见源 api.ts L1089-1104）[M4]
- `POST /api/factors/validate` — 体 `{ formula: string }` → `FactorValidateResponse`（见源 L1113-1120）[M4]
- `POST /api/factors/trial` — 体 `{ formula: string; asset_type?: 'stock'|'etf'; days?: number }` → `FactorTrialResponse`（见源 L1122-1133）[M4]
- `POST /api/factors/custom` — 体 `{ id?: string; label: string; group?: string; formula: string; description?: string; direction?: 'high'|'low'|'none' }` → `{ ok: boolean; id: string; version: number }` [M4]
- `POST /api/factors/custom/{factorId}/update` — 体同上（无 id）→ `{ ok: boolean; id: string; version: number; status: string }` [M4]
- `POST /api/factors/composite` — 体 `{ id?: string; label: string; group?: string; members: Record<string, number>; description?: string; direction?: 'high'|'low'|'none' }` → `{ ok: boolean; id: string; version: number }` [M4]
- `DELETE /api/factors/custom/{factorId}` — Query: `force?: 'true'` → `{ ok: boolean; id: string; removed_references?: string[] }` [M4]
- `POST /api/factors/custom/{factorId}/status` — 体 `{ status: 'draft'|'active'|'watch'|'retired' }` → `{ ok: boolean; id: string; status: string }` [M4]
- `POST /api/factors/custom/{factorId}/group` — 体 `{ group: string }` → `{ ok: boolean; id: string; group: string }` [M4]
- `POST /api/backtest/factor/run` — 体:
```ts
{ factor_name: string; symbols?: string[] | null; start?: string | null; end?: string | null
  n_groups?: number; rebalance?: 'daily'|'weekly'|'monthly'; weight?: 'equal'|'factor_weight'
  fees_pct?: number; slippage_bps?: number; asset_type?: 'stock'|'etf' }
```
  → `FactorBacktestResult`（见源 L1145-1161）[M4]
  （`asset_type` 本仓只接受 `'stock'|'etf'`，与实现一致——TSP pydantic 口径另有
  `'index'`，本仓不支持。**asset_type=etf 求值路由 kline_etf_enriched 面板
  2026-11-14 checkpoint §三十九**：此前校验在而路由缺——etf 请求静默用个股面板
  算因子的静默错数据收口；`end` 缺省/交易日轴按面日历；`/api/factors/trial` 同路由。）
- `POST /api/backtest/factor/batch` — 体同上（factor_names: string[]；`asset_type`
  约束同 run）→ `FactorBatchResult`（见源 L1163-1192，含 metrics_v2 NW/FDR 字段）[M4]

#### 挖掘 mining
```ts
interface MiningRequestV1 {
  factor_names: string[]; strategy_ids?: string[]
  symbols?: string[] | null; asset_type?: 'stock' | 'etf'; start?: string | null; end?: string | null
  budget_profile?: 'exploratory' | 'balanced' | 'strict'
  commission_pct?: number; stamp_tax_pct?: number; slippage_bps?: number
  correlation_threshold?: number; max_combination_factors?: number
  beam_width?: number; max_finalists?: number; force?: boolean
}
```
- `GET /api/backtest/mining/runs` → `{ items: MiningRun[] }`（MiningRun 形状见源 L1250-1265）[M4]
- `GET /api/backtest/mining/availability` — Query: `asset_type: 'stock'|'etf'; budget_profile: MiningBudgetProfile; start?; end?` → `MiningAvailability`（见源 L1207-1220）[M4]
- `GET /api/backtest/mining/runs/{runId}` → `MiningRun` [M4]
- `POST /api/backtest/mining/runs` — 体 `MiningRequestV1` → `MiningRun` [M4]
- `GET /api/backtest/mining/runs/{runId}/result` → `MiningResult`（大对象，见源 L1402-1420：summary/factors/correlation/regimes/candidates/folds/telemetry）[M4]
- `POST /api/backtest/mining/runs/{runId}/cancel` → `MiningRun` [M4]
- `POST /api/backtest/mining/auto` — 体 `MiningAutoStartPayload`（见源 L1282-1289）→ `MiningAutoStartResponse`（见源 L1291-1296，含 `screening: AutoScreening`）[M4]
- `POST /api/backtest/mining/runs/{runId}/candidates/{signature}/promote` → `ResearchCandidate` [M4]
- `POST /api/backtest/mining/runs/{runId}/candidates/{signature}/publish` → `{ ok: boolean; strategy_id: string }` [M4]
- `GET /api/backtest/mining/config` → `MiningScheduleConfig { mining_schedule_enabled: boolean; mining_schedule_weekday: number; mining_budget_profile: 'balanced'|'strict' }` [M4]
- `PATCH /api/backtest/mining/config` — 体 `Partial<MiningScheduleConfig>` → `MiningScheduleConfig` [M4]
- `GET /api/backtest/mining/runs/{runId}/events` — **SSE**；事件:
  - `progress` → data `{ payload?: {...} }`，前端合并 `{...parsed, ...parsed.payload}` 后作 `MiningRunProgress { phase, label?, done?, total?, percent?, elapsed_ms?, message? }`
  - 终态事件名: `succeeded` / `succeeded_with_budget_exhausted` / `failed` / `cancelled` / `interrupted` / `skipped_prerequisite`，data 含 `{ status?, message? }`；终态后前端回退到 REST 拉 run/result
  [M4]

#### 研究候选
- `GET /api/backtest/candidates` → `{ items: ResearchCandidate[] }`（形状见源 L1439-1450）[M4]
- `POST /api/backtest/candidates` — 体 `ResearchCandidateCreate`（见源 L1452-1460）→ `ResearchCandidate` [M4]
- `PATCH /api/backtest/candidates/{id}` — 体 `{ name?: string; status?: 'pending'|'validated'|'rejected' }` → `ResearchCandidate` [M4]
- `DELETE /api/backtest/candidates/{id}` → `{ ok: boolean }` [M4]

#### 参数优化 optimizer / robust / walk-forward（§四十三-2 翻真 2026-11-15）
- `GET /api/backtest/optimize/stream` — **SSE**（**未移植**：TSP 普通优化器未移植——本仓只移植 robust 族，`/api/backtest/optimize-robust/stream` SSE 在案。2026-11-16 定性勘误：此前误记「POST /api/backtest/optimize 同步制直接回全量结果」，该端点并不存在）；Query（param_grid/params/overrides 为 JSON 字符串）:
  `strategy_id, param_grid, objective, direction?, max_workers?, matrix_cache_max_mb?, params?, overrides?, symbols(逗号), start, end, matching, fees_pct, commission_pct, stamp_tax_pct, slippage_bps, max_positions, max_exposure_pct, initial_capital, position_sizing, mode('position'|'full'), holding_days` [M4]
  SSE 事件:
  - `job` → data `{ key: string }`（job_key 回吐，供 cancel）
  - `progress` → data `OptimizeProgress { type: string; done: number; total: number; best_score: number | null; shared_matrix_bytes?: number; elapsed_ms?: number }`
  - `done` → data `OptimizeResult`（形状见源 optimizerTask.ts L24-43）
  - `error` → data `{ message?: string }`；无 data = 断线（上限 5 次重连）
- `POST /api/backtest/optimize/cancel` — 体 `{ job_key: string }` [M4]（**未移植**：同上，普通优化器族未移植，2026-11-16 定性勘误）

#### Walk-forward
- `GET /api/backtest/walkforward/stream` — **SSE**；Query:
  `strategy_id, param_grid(JSON), objective, train_days, test_days, step_days, params?(JSON), overrides?(JSON), symbols(逗号), start, end, mode` [M4]
  SSE 事件:
  - `job` → data `{ key: string }`
  - `progress` → data `WFProgress { type: string; done: number; total: number; fold: number }`
  - `done` → data `WalkForwardResult`（形状见源 walkforwardTask.ts L35-45）
  - `error` → data `{ message?: string }`
- `POST /api/backtest/walkforward/cancel` — 体 `{ job_key: string }` [M4]

#### 稳健优化 optimize-robust（§四十三-2 翻真；上游 B 组 #18 更名族）
- `GET /api/backtest/optimize-robust/preview` — Query: `start, end, k_segments?=4` →
  `{ k_segments: number; windows: { start: string; end: string; days: number }[]; warnings: string[] }`
  （§四十三 RobustSplit K 窗日历等分；切不出段 → windows=[] + warnings 诚实提示，不 500）
- `GET /api/backtest/optimize-robust/stream` — **SSE**；Query（param_grid/params 为 JSON 字符串、
  symbols 逗号串）: `strategy_id, param_grid, objective, direction?, k_segments?=4,
  min_trades_total?=30, stage2_top_n?=20, max_workers?, matrix_cache_max_mb?, params?,
  overrides?, symbols?, start, end, matching, fees_pct, slippage_bps, max_positions,
  max_exposure_pct, initial_capital, position_sizing, mode('position'|'full'), holding_days`
  （**连接前 4xx 预检**：缺 strategy_id/param_grid/start/end 400 不占流槽）。SSE 事件:
  - `job` → data `{ key: string }`
  - `progress` → data `{ type: 'robust_optimizer_prepare'|'robust_optimizer_progress'|'robust_optimizer_stage2'; done; total; best_score? }`
  - `done` → data RobustResult（形状 = 源 robustTask.ts L58-76；results 行 params/score/median/
    worst/spread/oos_values/segments/trades_total/disqualified/rank/is_full/degradation）
  - `error` → data `{ message?: string }`
  编排 = Java 原生移植（StrategyOptimizeExe + domain strategy.optimize 数学核；共享面板
  经 BacktestMarketView 缓存——上游 prepare_matrix_optimization 对等物；composite/
  research_only 无参数 schema fail-closed 拒绝）。
- `POST /api/backtest/optimize-robust/cancel` — 体 `{ job_key: string }` → `{ ok: boolean[, message] }`
  （未知/已结束 ok:false；断开连接不取消任务——仅显式 cancel 生效；**V1 无任务去重与结果
  回放**：同参重连 = 新任务，偏差记录）

**walk-forward 编排翻面注（§四十三-2）**：上 walkforward/stream 同链翻真——IS 折强制
position 模式堵前视泄漏（test_start = train_end+1 隔断日）、无效折 transparent skip
（无 best_params / OOS 失败 / OOS 交易数 < 10）不混入聚合、summary 复利/退化/一致性；
`cache_telemetry`/`shared_market_data_bytes`/`shared_market_data_status` 本仓简化不返
（前端 WalkForwardResult 不消费——诚实缺位）。

---

### 2.9 AI 报告（财务 / 个股 / 复盘 / 轮动）[M5]

#### 财务数据面 [M6+]（FIN-501 真做 2026-11-14）
- `GET /api/financials/status` → `FinancialStatus`：`{available, tables:{table:{rows,symbols}}, last_sync, syncing}`（syncing 接 FinancialSyncExe 单飞标志）
- `GET /api/financials/metrics` — Query: `symbol?: string` → `{ data: FinancialMetricRecord[] }`（见源 L76-95，含 `[key: string]: any`）
- `GET /api/financials/income` — 同上 → `{ data: FinancialIncomeRecord[] }`
- `GET /api/financials/balance-sheet` — 同上 → `{ data: FinancialBalanceSheetRecord[] }`
- `GET /api/financials/cash-flow` — 同上 → `{ data: FinancialCashFlowRecord[] }`
- `GET /api/financials/shares` — 同上 → `{ data: FinancialSharesRecord[] }`
- `POST /api/financials/sync/{table}`（后台异步）→ `{ status:"ok", synced:{started, reason?} }`；
  table ∈ metrics/income/balance_sheet/cash_flow/shares/all，其余 **400**（上游 invalid table 同语义）。
  数据源=扶摇财务四端点（三大报表 + indicators），key 走用户密钥链（user_secrets(fuyao) → env → SYSTEM 池）；
  语义=上游 financial_sync 直移：**历史累积同步**（存量表只拉最新期、新标的补 8 期季报，按 (symbol,period_end)
  合并、各值列 announce_date 最新非空胜出——「覆盖/填空」区分）；metrics 恒单期（income limit=1 反查披露期 →
  indicators abilities 映射，bps=price/pb_mrq 快照推导）；shares 扶摇无股本接口→诚实空转（存量保留）；
  started=false+reason 为诚实降级（无 key/无标的/单飞冲突），前端轮询 /status 的 syncing 观察进度

#### AI 财务分析 [M5]
- `GET /api/financials/reports` → `{ reports: AiFinancialReport[] }`（见源 L147-156）[M5]
- `POST /api/financials/reports` — 体 `{ symbol: string; name?: string; focus?: string; content: string; periods?: number; summary?: string }` → `{ ok: boolean; report: AiFinancialReport }` [M5]
- `DELETE /api/financials/reports/{reportId}` → `{ ok: boolean }` [M5]
- `POST /api/financials/analyze` — **NDJSON 流**；体 `{ symbol: string; focus: string }`；行事件:
```ts
{ type: 'meta'; symbol?: string; summary?: string; periods?: number }
| { type: 'delta'; content?: string }
| { type: 'error'; message?: string }
| { type: 'done' }
```
  [M5]

#### AI 个股分析 [M5]
- `GET /api/stock-analysis/levels` — Query: `symbol: string; days: number`(默认120) → `StockLevels`（见源 L180-188，levels: Record<LevelType, PriceLevel[]> + dates/series）[M5]
- `GET /api/stock-analysis/reports` → `{ reports: AiStockReport[] }`（见源 L190-200）[M5]
- `POST /api/stock-analysis/reports` — 体 `{ symbol: string; name?: string; focus?: string; content: string; summary?: string; close?: number | null; levels?: Record<LevelType, PriceLevel[]> }` → `{ ok: boolean; report: AiStockReport }` [M5]
- `DELETE /api/stock-analysis/reports/{reportId}` → `{ ok: boolean }` [M5]
- `POST /api/stock-analysis/analyze` — NDJSON 流；体 `{ symbol: string; focus: string }`；行事件同财务分析，meta 额外带 `levels?: Record<LevelType, PriceLevel[]>; close?: number | null` [M5]

#### AI 大盘复盘 [M5]
- `GET /api/market-recap/reports` → `{ reports: AiReviewReport[] }`（见源 L626-635）[M5]
- `POST /api/market-recap/reports` — 体 `{ as_of: string; focus?: string; content: string; summary?: string; emotion_score?: number | null; emotion_label?: string }` → `{ ok: boolean; report: AiReviewReport }` [M5]
- `DELETE /api/market-recap/reports/{reportId}` → `{ ok: boolean }` [M5]
- `POST /api/market-recap/analyze` — NDJSON 流；体 `{ as_of: string | null; focus: string }`；行事件 meta 额外带 `as_of?: string; emotion_score?: number; emotion_label?: string` [M5]
- `GET /api/market-recap/dragon-tiger` — Query: `date?: string` → `DragonTigerPayload`（见源 L664-672）[M6+]。
  [M17-P1] 行级（stock_items/hot_money rows）新增：`concept_list?: string[] | null`（fuyao 原样透传，缺 → null）、
  `prev_boards?: number | null`（昨日连板数，enriched T-1 分区推导，缺 → null）、
  `ladder_note?: string | null`（口径化标注：首板/N连板/昨日首板/昨N连板；两分区皆无板 → null；
  enriched 读失败 fail-open 置 null，主榜数据不受影响）。
  [M19] 追加窗口口径：今日首板且近 3 交易日涨停日数 ≥2 → `3天{k}板`（k=2——首板
  意味昨日未板；T-2 分区缺按缺日不计，窗口不完整如实降级为 首板；连续口径优先，
  2 连板即使窗口达标也标连板）
- `GET /api/market-recap/auction-benchmark` — Query: `date?: string` → `AuctionBenchmarkPayload`（见源 L686-693）[M6+]

#### AI 概念轮动分析 [M5]
- `POST /api/rps/rotation-analyze` — NDJSON 流；体 `{ days: number; focus: string; kind: 'concept'|'industry'; level: number | null }`；行事件 meta 带 `days?: number; summary?: string` [M5]。
  **真做（2026-11-14）**：矩阵空 → error 事件（「暂无{维度}轮动数据…」，上游同文案）；矩阵在位 → 五族信号预计算
  （`RpsSignals` 上游 `_compute_rotation_signals` 直移：主线 recent≤10+latest≤10 / 新晋 earliest>30+latest≤20+jump≥20 /
  退潮 earliest≤10+latest>30+drop≥20 / 机构 σ≤5+avg≤20 / 游资 σ≥20，缺失日按日期归位补 999，TOP_N=8）→
  大盘背景段（指数报价面，情绪/涨停无数据段如实注明）→ prompt 块 → LLM 流（AI 未配置 → error 事件，永不 4xx）

---

### 2.10 设置 / 偏好 [按条目标注]

#### 核心设置
- `GET /api/settings` → `SettingsState`（见源 L1555-1581）[M6+]
- `POST /api/settings/tickflow-key` — 体 `{ api_key: string }` → `SaveTickflowKeyResult`（见源 L1584-1594，先探后存）[M6+]
- `DELETE /api/settings/tickflow-key` → `any`（源码未约束响应）[M6+]
- `POST /api/settings/onboarding/complete` → `{ ok: boolean; onboarding_completed: boolean }` [M6+]
- `POST /api/settings/ai` — 体 `{ provider?; base_url?; api_key?; model?; reasoning_effort?; codex_command?; codex_reasoning_effort?; user_agent?; max_output_tokens?: number; context_window?: number }` → `{ ok: boolean; ai_provider?; ai_model?; ai_openai_model?; ai_reasoning_effort?; ai_codex_model?; ai_codex_command?; ai_codex_reasoning_effort?; ai_configured?; ai_max_output_tokens?; ai_context_window? }` [M5]
- `DELETE /api/settings/ai` → `{ ok: boolean }` [M5]
- `GET /api/settings/preferences` → `Preferences`（大对象，见源 L1732-1794）[M1]
- `GET /api/settings/endpoints` → `EndpointManifest`（见源 L1544-1553）[M6+]
- `POST /api/settings/test_endpoint` — 体 `{ url: string; rounds?: number }` → `{ ok: boolean; url: string; rounds: number; success: number; median_ms: number | null; min_ms?: number | null; max_ms?: number | null; latency_ms?: number | null; error?: string }` [M6+]
- `POST /api/settings/switch_endpoint` — 体 `{ url: string }` → `{ ok: boolean; current_endpoint: string; error?: string }` [M6+]
- `POST /api/capabilities/redetect` → `CapabilitiesResponse` [M6+]

#### 数据源管理
- `GET /api/settings/data-sources` → `DataSourcesResponse`（见源 L1667-1673）[M6+]
- `GET /api/settings/data-sources/{name}` → `CustomSourceConfig`（见源 L1716-1721）[M6+]
- `POST /api/settings/data-sources` — 体 `CustomSourceConfig` → `DataSourcesResponse` [M6+]
- `DELETE /api/settings/data-sources/{name}` → `DataSourcesResponse` [M6+]
- `POST /api/settings/data-sources/reload` → `DataSourcesResponse` [M6+]
- `POST /api/settings/plugins/{name}/install`（6 分钟超时）→ `DataSourcesResponse & { install_ok: boolean; install_message: string }` [M6+]
- `DELETE /api/settings/plugins/{name}/install` → `DataSourcesResponse & { uninstall_ok: boolean; uninstall_message: string }` [M6+]
- `POST /api/settings/plugin-key` — 体 `{ plugin: string; api_key: string }` → `PluginKeyResult`（见源 L1684-1691）[M6+]
- `DELETE /api/settings/plugin-key/{plugin}` → `PluginKeyResult` [M6+]
- `POST /api/settings/data-sources/test` — 体 `{ provider: string; dataset: string; symbols?: string[]; config?: CustomSourceConfig }` → `DataSourceTestResult`（见源 L1675-1681）[M6+]
- `GET /api/settings/capability-matrix` → `CapabilityMatrix`（见源 L1656-1659）[M6+]

#### 偏好子端点（全部 PUT，除注明外）

> **本仓实现分两类**（2026-11-12 核对后补齐，此前 44 条全是 404/405）：
>
> | 类 | 含义 | 本仓行为 |
> |---|---|---|
> | **落库** | 值由前端读回、据此改变界面行为 | 存 `user_config_values`（键前缀 `pref.`），`GET /preferences` 叠加在默认值之上读回 |
> | **如实拒绝** | 要生效需本仓不存在的后端子系统 | 400 + 具体原因（`PREF-501`），**不静默落库** |
>
> 落库的：`nav-order` / `nav-hidden` / `dashboard-layout` / `watchlist-columns` /
> `screener-result-columns` / `assistant-mask` / `watchlist-groups-in-nav` /
> `realtime-quotes`，以及 `realtime-monitor` 的 7 个子键。其余 33 条拒绝——落库会让
> 用户看到「已开启」而实际什么都不发生。
>
> 两条容易误判的：
> - `assistant-auto-approve` 归**拒绝**：前端把它渲染成「已开启: 助手会不经确认直接
>   写入」，而真正的免确认分支在服务端确认闸门里；本仓闸门恒开，落库会让那句文案变假话。
> - `nav-order`/`nav-hidden` 原实现拒绝，理由是「本部署导航为固定投影」——**理由不成立**
>   （`Layout.tsx` 的 navItems 就是按这两个键渲染的）。现改为落库。
>
> **统一入口**：`PUT /api/settings/preferences/{slug}`；不认识的 slug → 400
> `PREF-501` 未知偏好项（不是 404）。

- `/api/settings/preferences/data-providers` — 体 `Partial<Pick<Preferences, 'daily_data_provider'|'adj_factor_provider'|'minute_data_provider'|'full_minute_data_provider'|'depth5_data_provider'|'realtime_data_provider'|'financial_data_provider'>>` → 同形状 Pick [M1]｜**本仓拒绝**：数据源路由在 `/api/routing`
- `/api/settings/preferences/data-source-job-timeouts` — 体 `{ data_source_job_timeout_s: number; data_source_long_job_timeout_s: number }` → 同形状 [M6+]
- `/api/settings/preferences/minute-batch-compress` — 体 `{ minute_batch_compress: boolean }` → 同形状 [M1]
- `/api/settings/preferences/daily-batch-compress` — 体 `{ daily_batch_compress: boolean }` → 同形状 [M1]
- `/api/settings/preferences/minute-sync` — 体 `{ minute_sync_enabled: boolean; minute_sync_days: number; minute_sync_segment_days?: number }` → `Preferences` [M1]
- `/api/settings/preferences/pipeline-pull-types` — 体 `{ pipeline_pull_a_share?: boolean; pipeline_pull_etf?: boolean; pipeline_pull_index?: boolean }` → 同三字段 [M6+]
- `/api/settings/preferences/pipeline-regime-enabled` — 体 `{ pipeline_regime_enabled: boolean }` → 同 [M6+]
- `/api/settings/preferences/regime-batch-params` — 体 `{ batch_days?: number; warmup_days?: number }` → `{ regime_batch_days: number; regime_warmup_days: number }` [M6+]
- `/api/settings/preferences/pipeline-index-symbols` — 体 `{ symbols: string }` → `{ pipeline_index_symbols: string }` [M6+]
- `/api/settings/preferences/realtime-quotes` — 体 `{ realtime_quotes_enabled: boolean }` → `{ realtime_quotes_enabled: boolean; realtime_allowed?: boolean; mode?: string; error?: string }` [M1]
- `/api/settings/preferences/realtime-quote-scope` — 体 `{ realtime_pull_stock?: boolean; realtime_pull_etf?: boolean }` → `Partial<Preferences>` [M1]
- `/api/settings/preferences/watchlist-groups-in-nav` — 体 `{ watchlist_groups_in_nav: boolean }` → 同 [M1]
- `GET /api/settings/preferences/quote-interval` → `{ interval: number; min_interval: number; max_interval: number }` [M1]
- `PUT /api/settings/preferences/quote-interval` — 体 `{ interval: number }` → 同上 [M1]
- `/api/settings/preferences/realtime-monitor` — 体 `{ sse_refresh_pages?: Record<string, boolean>; strategy_monitor_enabled?: boolean; strategy_monitor_ids?: string[]; screener_auto_run?: boolean; minute_intraday_refresh?: boolean; minute_intraday_refresh_interval?: number; monitor_ext_fields?: { concept: MonitorExtFieldItem | null; industry: MonitorExtFieldItem | null } }` → 同形状全字段 [M3]
- `/api/settings/preferences/system-notify` — 体 `{ enabled: boolean }` → `{ system_notify_enabled: boolean }` [M3]
- `/api/settings/preferences/feishu-webhook` — 体 `{ url: string; secret: string }` → `{ feishu_webhook_url: string; feishu_webhook_secret: string }` [M3]
- `/api/settings/preferences/wecom-webhook` — 体 `{ url: string }` → `{ wecom_webhook_url: string }` [M3]
- `/api/settings/preferences/custom-webhook` — 体 `{ url: string; secret?: string }` → `{ custom_webhook_url: string; custom_webhook_secret_set: boolean }` [M3]
- `/api/settings/preferences/email-smtp` — 体 `EmailSmtpConfig & { password?: string }` → `{ email_smtp_config: EmailSmtpConfig; email_smtp_password_set: boolean }`（EmailSmtpConfig 见源 L1796-1803）[M3]
- `POST /api/settings/preferences/webhook-test` — 体 `{ channel: 'feishu'|'wecom'|'custom'|'email' }` → `{ ok: boolean; detail: string }` [M3]
- `PUT /api/settings/preferences/wecom-bot` — 体 `{ bot_id: string; secret: string; enabled: boolean }` → `{ wecom_bot_id: string; wecom_bot_secret: string; wecom_bot_enabled: boolean; wecom_bot_status: WecomBotStatus }`（WecomBotStatus 见源 L1723-1730）[M3]
- `/api/settings/preferences/wecom-bot-toggle` — 体 `{ enabled: boolean }` → `{ wecom_bot_enabled: boolean; wecom_bot_status: WecomBotStatus }` [M3]
- `/api/settings/preferences/webhook-enabled-default` — 体 `{ enabled: boolean }` → `{ webhook_enabled_default: boolean }` [M3]
- `/api/settings/preferences/webhook-default-channels` — 体 `{ channels: string[] }` → `{ webhook_default_channels: string[] }` [M3]
- `/api/settings/preferences/pipeline-schedule` — 体 `{ hour: number; minute: number }` → 同 [M6+]
- `/api/settings/preferences/review-schedule` — 体 `{ enabled: boolean; hour: number; minute: number }` → 同 [M5]
- `/api/settings/preferences/review-push` — 体 `{ channels: string[] }` → `{ review_push_channels: string[] }` [M5]
- `/api/settings/preferences/depth-polling-interval` — 体 `{ interval: number }` → `{ depth_polling_interval: number }` [M3]
- `/api/settings/preferences/limit-ladder-monitor` — 体 `{ enabled: boolean }` → `{ limit_ladder_monitor_enabled: boolean }` [M3]
- `POST /api/settings/preferences/limit-ladder-monitor/run` → `{ ok: boolean; count: number; msg: string }` [M3]
- `/api/settings/preferences/depth-finalize-time` — 体 `{ hour: number; minute: number }` → 同 [M3]
- `/api/settings/preferences/nav-order` — 体 `{ nav_order: string[] }` → 同 [M6+]
- `/api/settings/preferences/nav-hidden` — 体 `{ nav_hidden: string[] }` → 同 [M6+]
- `/api/settings/preferences/instruments-schedule` — 体 `{ hour: number; minute: number }` → 同 [M6+]
- `/api/settings/preferences/enriched-batch-size` — 体 `{ size: number }` → `{ enriched_batch_size: number }` [M6+]
- `/api/settings/preferences/index-daily-batch-size` — 体 `{ size: number }` → `{ index_daily_batch_size: number }` [M6+]
- `GET /api/settings/preferences/watchlist-columns` → `{ columns: any[] | null }`（源码 any）[M1]
- `PUT /api/settings/preferences/watchlist-columns` — 体 `{ columns: any[] }` → 同 [M1]
- `GET /api/settings/preferences/screener-result-columns` → `{ columns: any[] | null }` [M2]
- `PUT /api/settings/preferences/screener-result-columns` — 体 `{ columns: any[] }` → 同 [M2]
- `PUT /api/settings/preferences/mainline-filter` — 体 `{ min_members?: number; max_members?: number; blacklist?: string[]; exclude_st?: boolean }` → `MainlineFilter`（见源 L611-616）[M6+]

#### 推送渠道 / 事件路由（`notification_channels` / `notification_routes`）[M110/M111]

```ts
interface NotifyChannelVO { id: number; name: string; channel_type: string
  config: string | null; enabled: boolean; has_secret: boolean; updated_at: string | null }
// config 是不含敏感字段的 JSON 文本（敏感子集整体进 user_secrets，行内只留 secret_ref）
interface NotifyRouteVO { event_type: string; channel_ids: number[]
  throttle_sec: number; quiet_start: string | null; quiet_end: string | null
  enabled: boolean; updated_at: string | null }
```

- `POST /api/settings/notify/channels` — 体 `NotifyChannelCmd`（`name`/`channel_type`/`config`/`enabled`）→ `NotifyChannelVO` [M110]
- `GET /api/settings/notify/channels/list` → `NotifyChannelVO[]`（本人渠道，按 id 升序）[M110]
- `PUT /api/settings/notify/channels/{id}` — 体同上（`config` 敏感键留空 = 保留原密钥）→ `NotifyChannelVO` [M110]
- `DELETE /api/settings/notify/channels/{id}` → `null`。**级联**：删本人路由里对该渠道的引用，摘空的整行一并删除（`channel_ids = []` 的行永远发不出、且再保存会被 `NOTIFY-006` 拒——不留坏数据）[M111]
- `POST /api/settings/notify/channels/{id}/test` → `{ ok: boolean; error: string | null; latency_ms: number }`（网关失败 `ok=false`，不抛 500）[M110]
- `PUT /api/settings/notify/routes` — 体 `NotifyRouteCmd`（`event_type`/`channel_ids`/`throttle_sec`/`quiet_start`/`quiet_end`/`enabled`，upsert 语义）→ `NotifyRouteVO` [M110]
- `GET /api/settings/notify/routes/list` → `NotifyRouteVO[]`（本人路由，按 event_type 升序）[M110]
- `DELETE /api/settings/notify/routes/{eventType}` → `null`。**M111 新增**：此前只有 PUT/list——保存路由后没有撤销入口（清空 `channel_ids` 会被 `NOTIFY-006` 拒），配置面只能加不能减。错误面两分：未知 `eventType` → **400** `NOTIFY-005`（写错了）；本人名下无该行 → **404** `NOTIFY-007`（没有这个资源，重复删同义；前端据此把行从本地移除）。跨用户删不掉（`DELETE` 按 `user_id` 限定，不泄露他人是否存在）。审计 `NOTIFY_ROUTE_CHANGE {op:'delete', eventType, throttleSec}`——先读后删，事后方能回答「关掉的是哪条外推」[M111]

> **本族 casing 已收口**（M110）：`NotifyChannelVO`/`NotifyChannelCmd`/`NotifyRouteVO`/
> `NotifyRouteCmd`/`PushSubscriptionVO` 全部显式 `@JsonProperty` snake——**响应与
> 请求两侧都改**。只改 VO 会让请求体里 `event_type` 落到 camel 组件上读成 null，
> 报出的 `NOTIFY-005「不支持的事件类型: null」` 把排查方向指向语义而不是键名。

---

### 2.11 Pipeline / 数据管理 [M6+]

> **契约键 casing（M110 统一口径）**：本族与设置族的 record 响应/请求一律
> **snake_case**（AGENTS.md 首条工程约定）。历史上有若干 record 漏了
> `@JsonProperty` 而 wire 出 camelCase。M110 已修 notify 与 push 两族——
> 移动端保存告警路由曾因请求体 `channel_ids`/`event_type` 对不上组件名而
> **100% 失败**（NOTIFY-005「不支持的事件类型: null」；文案指向「事件类型」，
> 实际是键名，属极易误导的错误面），且渠道行读成 `channel_type === undefined`
> （渠道类型显示空、含密钥标记永不出现）。其余存量（`PipelineJob` 六键 /
> `QualitySnapshot` 五键 / `MarketIndicators` 十七键 / `RunResult`·`SyncResult`
> 等）逐条登记在 `docs/api-contract-camel-baseline.json`，只减不增；静态守卫
> `scripts/dev/check-contract-camel.py --check`（CI endpoint-guard）对**新增**
> 漂移直接失败。

- `POST /api/pipeline/run` → `{ job_id: string; reused: boolean }` [M6+]
- `GET /api/pipeline/jobs` — Query: `limit: number`(默认20) → `{ active_id: string | null; jobs: PipelineJobSummary[] }` [M6+]
- `GET /api/pipeline/jobs/{id}` → `PipelineJob`（见源 L3516-3537；status: 'pending'|'running'|'succeeded'|'failed'，log/result 等）[M6+]
- `POST /api/pipeline/jobs/{id}/cancel` → `{ cancelled: string }` [M6+]
- `GET /api/data/status` → `DataStatus`（大对象，见源 L3557-3607）[M6+]
  （**etf 三表位真值 2026-11-14 checkpoint §四十，§四十一 勘误**：`etf_daily`
  （上游 `_safe_aggregate_etf_daily` **归一化输出**形状 rows/earliest_date/
  latest_date/symbols_covered/trading_days——SQL 内别名 earliest/latest 是中间
  列名非契约键，vendor Data 页按 TableStats 读键；footer 口径 O(分区数) 不读
  数据页）+ `etf_enriched`（个股 enriched 同形 rows/earliest_date/latest_date/
  symbols_covered/trading_days）+ `etf_instruments`（rows/symbols/named 三键）
  ——Data 页 etf 卡片点亮；无数据 → null 优雅降级。）**§四十二 剩余槽位真值
  收口**：`daily`（kline_daily footer 口径；vendor Data 页 hasData 门只认
  instruments/daily 两键——本槽位非 null 即解锁整页首装空态）+ `index_daily`
  （kline_index_daily 同构）+ `index_instruments`（rows/symbols_covered/named，
  latest_as_of 恒 null）+ `adj_factor`（日期边界对齐 kline_daily 覆盖区间，
  上游 `_safe_aggregate_adj_factor` 语义）+ `minute`（分区目录轻量口径
  rows/symbols_covered 恒 0，上游 `_safe_aggregate_minute` 同形）+ `financials`
  （五表 rows/symbols）+ storage 块 daily/minute/adj_factor 真实聚合；
  `instruments`（个股目录——本仓无写入方，标的目录从 kline 分区推导）与
  `index_enriched`（指数无复权/停牌面）恒 null 诚实缺位。）
- `GET /api/etf/board` → `{ as_of: string | null; total: number; rows: { symbol:
  string; name: string | null; close: number | null; change_pct: number | null;
  volume: number | null; amount: number | null }[] }`（**§四十一 ETF 看板**，
  vendor custom/etf 扩展页数据底座：instruments_etf 目录 × kline_etf_enriched
  最新分区 left-join，涨跌幅对次新分区前复权收盘计算；零外呼纯本地投影——
  目录有而行情缺行情列 null 不补零，行情有而目录缺追加 name=null 行；
  as_of=null 冷启动优雅降级。实时快照复用 /api/fund/snapshot 场内档，
  日K 明细走 /api/kline/daily 面路由。）
- `POST /api/data/clear` → `{ deleted_files: number }` [M6+]
- `POST /api/data/refresh-cache` → `{ ok: boolean }` [M6+]
- `GET /api/data/schema/{table}` → `{ name: string; type: string; desc: string }[]` [M6+]

---

### 2.12 扩展数据 ext-data / 分析菜单 [M6+]

#### 扩展数据：本仓实现状态（2026-11-13）

**已实现（真数据面）**：`GET /api/ext-data`、`POST`（新建）、`PUT /{id}`（编辑）、
`DELETE /{id}`、`GET /{id}/rows`（snapshot 与 timeseries 分区两形态）、
`GET /{id}/dimension-members`、`GET /schema-all`、`GET /{id}/values`、
`POST /{id}/ingest`（timeseries 按日分区合并写入）、`GET /{id}/config/export`、
`POST /config/inspect`、`POST /config/import`、`POST /detect-url`、
`POST /presets/{id}/fetch`、`POST /{id}/upload`（CSV）、`POST /detect-fields`（CSV）、
`GET /{id}/series`（intraday/daily）、`POST /{id}/fix-symbol`。

**本地面（2026-11-13 真做）**：

- `POST /{id}/upload` — multipart `file` + Query `snapshot_date?` → `{status, rows, date}`。
  CSV 侧与上游同口径：UTF-8 严格解码失败回退 GB18030 系；分隔符自动判定（`,`/`;`/Tab/`|`）；
  列名去 `(...)` 注释并加序号去重；`symbol_map`/`code_map` 的 mapped/computed 两形态；
  symbol 归一（instruments 维表优先 → 6 开头 `.SH` / 其余 `.SZ`）；配置声明字段缺失 → 400。
  **Excel（`.xlsx`/`.xls`）亦真做**（Apache POI `WorkbookFactory`，公式取缓存值、
  空白单元格保留 null 不补零），与 CSV 共用同一条清洗/映射/落盘链；损坏文件 → 400 具体原因。
  上限 50MB（上游 `_MAX_UPLOAD_BYTES` 同值）。
- `POST /detect-fields` — multipart `file`（CSV / Excel）→ `{fields[{name,dtype,label}], rows,
  symbol_candidates[], code_candidates[]}`；dtype ∈ int/float/bool/string（采样 200 行全匹配才定）。
- `GET /{id}/series` — Query `field`、`date?`、`symbols?`(逗号)、`days?`(默认10, 1..60)、
  `granularity?`(auto/intraday/daily)。时序表专属（快照表 → 400）。
  intraday：每标的 `[HH:MM:SS, value]`，要求 `pull.time_field`；daily：近 N 个实际存在分区
  每日一值 `[YYYY-MM-DD, value]`（同日多行取末个非空）。空值点剔除、无分区不回退其他窗口。
- `POST /{id}/fix-symbol` → `{status, fixed_files}`：把已有数据的 symbol 归一为 `代码.交易所`
  （维表优先）；已规范则 `fixed_files=0`（不无谓重写）。
- `GET /{id}/dimension-intraday` — Query `field`、`value`、`date?` →
  `{ status; reason?; date; basis?; member_count?; members_with_minute?;
  points: [{ time: 'HH:mm'; sector: number|null; market: number|null }] }`。
  板块等权分时：成分股（维度标签分隔边界完整匹配）× 当日分钟K，
  ref 优先前一交易日日K收盘（basis=prev_close/first_close/mixed），停牌分钟 forward-fill，
  全市场对照线并行；`|pct|>0.21` 脏点剔除。无分钟分区/无成分 → `no_data`/`empty` 诚实状态。

**拉取族真做（2026-11-14 撤 EXTDATA-501 余面，checkpoint §十四）**：

- `PUT /{id}/pull` — 体（上游 PullConfigReq 白名单键）：`{url(必填), method, headers,
  body, response_path, field_map, schedule_minutes(默认1440), schedule_seconds(≥10,
  优先于 minutes), enabled, schedule_time("HH:MM" 北京时间), schedule_period(daily|
  weekly|monthly), schedule_day, schedule_trading_only, time_window_start/end,
  date_param, date_format(iso|compact|ts_s|ts_ms), time_field, since_param, auth{
  type: none|bearer|header|query, header?, param?, key_ref?}, timeout_seconds(默认30),
  page_param, page_size_param, page_size, page_start, max_pages}` → `{status:"ok",
  pull:{...}}`（执行态键 last_run/last_status/last_message/last_rows 保留；auth 缺省
  沿用旧配置且 key_ref 丢失防护；保存后调度器即时刷新）
- `GET /{id}/api-key` → `{key_set, masked_key}`（只回脱敏值，不回明文）
- `PUT /{id}/api-key` — 体 `{key}`（空串清除）→ `{status, key_set, masked_key}`；
  Key 存 `{data.dir}/user_data/secrets.json`（POSIX 0600 + env `EXT_{ID}_API_KEY`
  兜底），不落 config.json（导出/备份链防泄漏）；会话 Cookie（tickflow_hub_access）
  当凭据保存即拒绝（24h 有效期不能当服务间长期凭据）
- `POST /{id}/pull/test` → `{status:"ok", total_rows, preview[:5], has_symbol}`
  （请求外部 API 预览，**不落盘**；不带日期参数）
- `POST /{id}/pull/run` → `{status:"ok", rows, date}`（拉取 + 落盘 + last_run 状态
  写回；失败也写回 last_status=error 后 400）
- `POST /{id}/backfill?start&end` → `{status:"ok", total_days, fetched, skipped_existing,
  empty, failed[], rows_written}`（按本地 enriched 交易日历逐日回补 timeseries 分区；
  幂等——已有分区跳过；404=该日无快照计入 empty；429 退避 30s 重试一次、连续 3 日
  中止（幂等重跑续补）；日间隔 0.3s 限速；单次上限 120 天）
- **调度器** `ExtPullScheduler`（`app.extpull.scheduler.enabled=false` 关闭）：间隔制
  （schedule_seconds 优先，下限 10s，time_window_start/end 支持跨午夜）与固定时刻
  （schedule_time + period daily/weekly/monthly + trading_only 跳周六日；last_run ≥
  当日目标则跳过——重启不重拉，解析失败按未拉过，拉取幂等宁可重拉）双模式
- **金融契约（fail-closed）**：date_param 已配置时响应行 date（若提供）必须与请求日
  一致（防服务端忽略日期参数把当日值写进历史分区）；鉴权配置了但 Key 未设置 → 不发
  请求直接报错；0 行 = 失败不写（空分区会被前端误读为已同步）
- **诚实边界**：两级拉取 fanout 不移植（上游特定数据服务形态，配置即拒绝并指明）；
  策略缓存失效不做（本仓无 strategy_cache 依赖 ext 表）

新增两个写端点（前端对话框一直调用、原先无后端）：

**评估面（M140 真做，2026-11-25）**：扩展时序数值字段进入策略评估链——

- **列名合成** `ext_{config_id}_{field}`（`\W → _` Unicode 消毒，中文字段名保留；
  上游 ext_factors.ext_column_name 直移）。显示投影键独立命名空间
  `{config_id}__{field}`（双下划线，原始字段名）。
- **消费面四处（M140）→ 七处（M142 回测翻面）**：①`/api/screener/run`
  conditions/order_by（严格 PIT，SCREENER-008 未知列 loud）；②`overlay_filter`
  覆盖条件（保存门 STRATEGY-005 与运行链白名单同源——选股 run_preset / 组合
  子策略 / 监控 strategy 规则 / **回测策略路径（M142，只进 entry，composite
  自身 loud 拒）**四处求值，值 = 当日截面）；③`GET /api/watchlist/enriched`
  ext_columns（display 轨）；④`GET /api/screener/limit-ladder` ext_columns
  （display 轨，未知 spec 静默跳过同 bar 列口径）；⑤**回测 entry_filters**
  （M142，个股级决策日分区 / 市场级上一交易日分区 loud，见 §2.8）；⑥**回测
  csg_ 条件扩展列引用**（M142，extLookup 缝严格 PIT）；⑦**监控 truth 闭包
  csg_ 扩展列**（M142，评估日截面——与⑥同批扩白名单：校验域=求值域，两个
  消费面同扩才不产生死条件）；⑧**alerts ext_columns 显示投影**（M143，display
  轨取最新分区，string 字段出原值）。
- **求值纪律**：snapshot 表不进评估面（回看即未来函数，上游
  numeric_timeseries_ext_columns 同口径）；扩展列仅支持当日截面标量比较（cross /
  days>0 loud 拒——无窗口历史可回看，放行即恒 false 的静默死条件）。
- **诚实边界（登记尾巴）**：因子矩阵注入 / scoring 表达式引用扩展列——本仓
  scoring 取值面为固定目录（scoringValue），表达式引用不存在则不属缺口，因子
  检验面板的 ext 列注册随因子平台批。

- `GET /api/ext-data/{id}/values` — Query: `field: string; limit?: number`(默认200, ≤1000)
  → `{ id; field; date; total; distinct; values: [{ value; count }] }`；未知字段 → 400
- `GET /api/ext-data/{id}/config/export` → ZIP（`manifest.json` + `ext_data/{id}/config.json`），
  **剥掉 URL 上的凭据 query 参数与运行时状态字段**（`last_run`/`last_status`/`next_run` 等）
- `POST /api/ext-data/config/inspect` — multipart `file` → `{ id; label; mode; fields;
  field_count; conflict; requires_key; has_pull; pull_url; pull_method; warnings }`，**不落盘**
- `POST /api/ext-data/config/import` — multipart `file` + `config_id?` → `ExtDataConfig`；
  重名 → **409**（现有配置/数据/Key 均保留）；导入表的 `pull.enabled` 恒置 false

#### 上游契约（形状参考）

```ts
interface ExtDataField { name: string; dtype: string; label: string }
interface ExtDataConfig {
  id: string; label: string; mode: 'snapshot' | 'timeseries'
  fields: ExtDataField[]; description?: string
  symbol_map?: Record<string, string>; code_map?: Record<string, string>
  created_at: string; updated_at: string
  latest_sync_date?: string | null; date_range?: string[] | null
  pull?: PullConfig | null   // 见源 L3622-3638
}
```

- `GET /api/ext-data` → `{ items: ExtDataConfig[] }` [M6+]
- `POST /api/ext-data` — 体 `{ id: string; label: string; mode: 'snapshot'|'timeseries'; fields: ExtDataField[]; description?: string; symbol_map?: Record<string,string>; code_map?: Record<string,string> }` → `ExtDataConfig` [M6+]
- `PUT /api/ext-data/{id}` — 体 `{ label?: string; fields?: ExtDataField[]; description?: string }` → `ExtDataConfig` [M6+]
- `DELETE /api/ext-data/{id}` → `{ status: string }` [M6+]
- `GET /api/ext-data/{id}/rows` — Query: `date?: string; limit?: number; columns?: string`(逗号) → `ExtDataRowsResult`（见源 L3675-3684）[M6+]
- `GET /api/ext-data/{id}/dimension-members` — Query: `field: string; value: string; date?: string; limit?: number` → `DimensionMembersResult`（见源 L3686-3695）[M6+]
- `GET /api/ext-data/{id}/dimension-intraday` — Query: `field: string; value: string; date?: string` → `DimensionIntradayResult`（见源 L3697-3711）[M6+]
- `POST /api/ext-data/{id}/upload` — multipart `file`(CSV); Query: `snapshot_date?: string` → `{ status: string; rows: number; date: string }` [M6+]
- `POST /api/ext-data/{id}/ingest` — 体 `{ date?: string; rows: Record<string, unknown>[] }` → `{ status: string; rows: number; date: string }` [M6+]
- `GET /api/ext-data/schema-all` → `{ items: { id: string; label: string; mode: string; columns: { name: string; type: string; label: string }[] }[] }` [M6+]
- `PUT /api/ext-data/{id}/pull` — 体:
```ts
{ url: string; method?: string; headers?: Record<string, string>; body?: string
  response_path?: string; field_map?: Record<string, string>
  schedule_minutes?: number; enabled?: boolean
  time_window_start?: string | null; time_window_end?: string | null }
```
  → `{ status: string; pull: PullConfig }` [M6+]
- `POST /api/ext-data/{id}/pull/test` → `{ status: string; total_rows: number; preview: Record<string, unknown>[]; has_symbol: boolean }` [M6+]
- `POST /api/ext-data/{id}/pull/run` → `{ status: string; rows: number; date: string }` [M6+]
- `POST /api/ext-data/presets/{id}/fetch` → `{ status: string; rows: number }` [M6+]
- `POST /api/ext-data/detect-fields` — multipart `file` → `{ fields: ExtDataField[]; rows: number; symbol_candidates: string[]; code_candidates: string[] }` [M6+]
- `POST /api/ext-data/detect-url` — 体 `ExtDataDetectUrlRequest`（见源 L3640-3647）→ `ExtDataDetectUrlResult`（见源 L3649-3658）[M6+]
- `POST /api/ext-data/{id}/fix-symbol` → `{ status: string; fixed_files: number }` [M6+]

#### 分析菜单（概念/行业维度分析页）
```ts
interface AnalysisMenu {
  id: string; label: string; icon: string; data_source: string
  template: 'dimension_rank' | 'ranking' | 'table'
  dimension_field?: string | null; rank_field?: string | null
  group_columns: AnalysisColumn[]; detail_columns: AnalysisColumn[]   // AnalysisColumn 见源 L3713-3723
  default_sort?: { field: string; order: 'asc' | 'desc' } | null
  visible: boolean; order: number
  created_at?: string | null; updated_at?: string | null; builtin?: boolean
}
```
- `GET /api/analysis-menus` → `{ items: AnalysisMenu[] }` [M6+]
- `GET /api/analysis-menus/{id}` → `AnalysisMenu` [M6+]
- `POST /api/analysis-menus/{id}` — 体 `Omit<AnalysisMenu, 'id'|'created_at'|'updated_at'|'builtin'>` → `AnalysisMenu` [M6+]
- `POST /api/analysis-menus/reorder` — 体 `{ ids: string[] }` → `{ items: AnalysisMenu[] }` [M6+]
- `DELETE /api/analysis-menus/{id}` → `{ status: string }` [M6+]

---

### 2.13 Regime（市场环境 / 情绪周期 / 主线）[M6+]

```ts
type RegimeState = 'strong' | 'lean_strong' | 'range' | 'lean_weak' | 'weak'
interface RegimeRow { /* 见源 api.ts L481-515: date, state, score, limit_up, limit_down, broken_limit, max_consecutive, seal_rate, up_count, down_count, up_ratio, index_pct, above_ma20_pct, total_amount, avg_turnover + 可选子维度分/阶段/梯队字段 */ }
```

- `GET /api/regime/history` — Query: `start?; end?; limit?` → `{ rows: RegimeRow[]; total: number }` [M6+]
- `GET /api/regime/latest` → `{ row: RegimeRow | null }` [M6+]
- `GET /api/regime/states` — Query: `days: number`(默认60) → `{ distribution: { state: RegimeState; label: string; count: number; pct: number }[]; days: number }` [M6+]
- `GET /api/regime/coverage` → `{ rows: number; earliest_date: string | null; latest_date: string | null }` [M6+]
- `POST /api/regime/recompute` — Query: `start?; end?` → `{ ok: boolean; computed: number; phase_days?: number; mainline_rows?: number }` [M6+]
- `GET /api/regime/phases` — Query: `start?; end?` → `PhaseSegments`（见源 L571-588）[M6+]
- `GET /api/regime/mainline` — Query: `top: number`(默认10); `kind: 'concept'|'industry'`(默认concept); `start?; end?` → `MainlineResult`（见源 L618-623）[M6+]
- `POST /api/regime/mainline/recompute` → `{ ok: boolean; rows: number }` [M6+]

**真做面（2026-11-13 深夜，checkpoint §十三）**：history/latest/states/phases/recompute 五端点真做——enriched 个股面板按日聚合（上游 regime_builder.py 直移：涨跌家数/涨跌幅分布/涨跌停计数/断板/梯队指标/晋级率/MA20 上方占比）→ `RegimeMath` 4 维评分（赚钱 0.35/投机 0.25/抗跌 0.20/趋势 0.20，p15/p85 校准阈值）→ 五档 state；`MarketPhase` 情绪周期六相（冰点/启动/主升/高潮/退潮/修复）全序重标（EMA α=1/3 + 连续 2 日确认 + 大盘弱档否决）。落档 `{data.dir}/regime_history/history.json`（区间重算合并区间外行）；recompute 单飞（并发 400 REGIME-RECOMPUTE-BUSY）；limit/days 越界 400。**诚实边界**：index_pct 恒 0（无指数日K面——趋势维 0.50 权重取中性，不伪造看多看空）；无 ST 剔除（无 instruments 名称面）；mainline 两端点保持 REGIME-ML-001 拒绝；/phases 段 top_mainlines 恒空表。

### 2.14 零散收尾族（TSP v0.3.35/v0.3.36 回移面）[本轮]

判定与偏离总账见 `docs/scattered-endpoint-closeout-2026-11-12.md`；
本节编目录入契约，实现状态以基线表为准。

- `GET /api/data/integrity` → `{ report: IntegrityReport | null }`（null=未自检）
- `POST /api/data/integrity/scan` — 体 `{ lookback_days: number; asset_types: ('stock'|'etf'|'index')[] }` → `{ job_id }`（异步，轮询 job）
- `POST /api/data/integrity/repair` — 体 `{ report_id: string }`(32 位十六进制) → `{ job_id }`（异步：按报告逐日精准回补 missing/corrupt → 自动复检落新报告；409=报告已变化，400=无可修补项，403=日K能力缺失；仍有可修补项时任务失败并带原因）
  **`enriched_sync`（M149，2026-11-27）**：复检报告新增该键——修补只写原始日K分区，
  而分析面（选股/回测/自选/监控真值）优先读 enriched 分区，故修补后按**被触摸标的**
  重算 enriched（stock → kline_daily_enriched，etf → kline_etf_enriched）。
  形 `{ stock?: {symbols, rows}, etf?: {...}, skipped_assets?: string[], errors?: string[] }`；
  index 无 enriched 生产面 → `skipped_assets` 如实列出；单族失败进 `errors` 且并入
  `repair_error`（不报「修好了」）。
- `POST /api/pipeline/adj-factor/run` → `{ job_id: string; reused: boolean }`（单飞行；进度轮询 `GET /api/pipeline/jobs/{id}`）
- `GET /api/backtest/mining/lock` → `{ held; mine; holder; holder_source; holder_alive; pid_consistent; active_runs; store_idle_seconds; stale_after_seconds; force_releasable; reason }`（本部署受管语义：held=活 worker）
- `POST /api/backtest/mining/lock/recover` → 同 GET（幂等回显）
- `POST /api/backtest/mining/lock/force-release` → 400 MINING-LOCK-501（替代路径=对具体任务 cancel）
- `POST /api/watchlist/prepare` — 体 `{ symbols: string[] }`(1–50，须在已保存自选内) → `{ results: { symbol; status: 'ready'|'no_data'|'unsupported'|'failed'|'busy'; message }[] }`（本部署不产出 unsupported/busy）
- `PUT /api/intraday/subscriptions/{clientId}` → `{ lease_seconds: number }`（本部署诚实空租约 0）
- `DELETE /api/intraday/subscriptions/{clientId}` → `{ status: 'released' }`
- `GET /api/ext-pages/{id}/bundle.js` → 400（扩展运行时未建）
- `POST /api/extension-packages` → 400（安装链未建）
- `POST /api/custom/source-packages/{name}/manage` → **404**（空集按名定位）
- `GET /api/backtest/lab/report` → 聚合只读视图 `{generated_at, mining.last_run, guardian{profiles, by_status, alerts, last_run}, slots{active_mined, active_mined_ids, limit, full}, combinations}`（每段数据源独立降级为空统计）

### 2.15 策略守护 Guardian（.scratch/guardian/，2026-11-12 真做）

路由前缀 `/api/backtest/guardian`（api-contract 类型镜像 api.ts:2703-2808）：

- `GET /api/backtest/guardian/overview` → `{items: GuardianProfile[], config, active_run: GuardianRun|null, combinations: GuardianCombinations|null}`（active_run 存在时前端 2s 轮询）
- `POST /api/backtest/guardian/{strategyId}/adopt` — 体 `{objective}`（白名单 sharpe/annual_return/max_drawdown）→ `{ok, strategy_id, run_id}`；幂等入护 + 入队复验；单飞 409
- `POST /api/backtest/guardian/{strategyId}/drop` → `{ok, strategy_id}`（drop，只删档案；不存在的档案 404 GUARDIAN-PF）
- `POST /api/backtest/guardian/{strategyId}/rerun` → `{ok, strategy_id, run_id}`
- `POST /api/backtest/guardian/run` → `{ok, run_id}`（全部档案复验）
- `GET /api/backtest/guardian/runs?limit=` → `{items[]}`（limit 1..100）
- `GET /api/backtest/guardian/runs/{runId}` → run 投影（succeeded 族附 summary）
- `GET /api/backtest/guardian/runs/{runId}/events` — SSE（Last-Event-ID 续传 + 15s 心跳；queued/running/cancelling/progress/终态）
- `POST /api/backtest/guardian/combinations/scan` → `{ok, run_id}`（healthy 两两 corr≤0.7 出建议，落 combinations.json；只产建议不自动建组合）
- `POST /api/backtest/guardian/combinations/create` — 体 `{a, b}`（策略 id 对）→ `{ok, strategy_id, created}`（票08 真做：composite 组合落地。fail-closed：建议对必须在最近一次扫描结果中（无序对匹配）→ GUARDIAN-001 400「不在最新组合建议中」；enriched 日历锚缺失 → 400；子策略须为在册叶子（嵌套 composite / 未知 id → 400）；幂等（已存在 → created:false）；累计上限 50。落地 = `user_data/strategies/composite/{id}.json` 组合定义（id = `guardian_combo_<sha256 前 16 hex>`，无序对派生幂等；上游 blake2b-8B 的同位替代）+ trailing_reference 基线旁路落（provenance=guardian_combination，objective=sharpe）。组合可跑：回测（`strategy_id=combo` 经 composite 执行语义——children 展开评估、entry 并/交 merge_mode+min_confirm、exit 来源投影 maxHold 封顶 250、score 排名归一加权 ×100；`strategy_info.source=composite`）与选股（`/api/screener/run_preset`，融合分合并）与守护复验轮换；`/api/screener/strategies` 目录含组合条目）
- `GET/PATCH /api/backtest/guardian/config` → 5 键 `{guardian_schedule_enabled, guardian_watch_pct, guardian_retire_pct, guardian_k_max, guardian_lab_mined_slot_limit}`；PATCH 局部合并，watch≥retire 联动重置 0.2/0.5

错误码：GUARDIAN-NF 404（run 隔离谓词）、GUARDIAN-PF 404（档案定位）、GUARDIAN-ACTIVE 409（全局单飞）、GUARDIAN-OBJ 400（objective 白名单外）、**GUARDIAN-403 403（M107 归属校验）**。挖掘发布（`/api/backtest/mining/.../publish`）成功后旁路落 mining_gate 基线 + `lab_mined_slot_limit` 名额门（满则发布 409）。

**M107 归属校验（全局单份池 → 写面仅 ADMIN）**：档案池 `user_data/strategy_guardian/`、combination 定义（`user_data/strategies/composite/`）与 `guardian.*` 五键配置都是**全局单份**（上游单用户桌面的移植票面；档案键是策略 id，策略目录本身全局共享，per-user 子目录会与上游文件面语义分叉）。多用户下写面不设门时，任一普通用户 `drop` 即删他人档案、`PATCH config` 即改全局调度闸 —— 故**写面收敛 ADMIN**（同 EVT-403 / KNOW-403 先例）：

| 面 | 门 | 说明 |
|---|---|---|
| adopt / drop / rerun / run / combinations/{scan,create} / config PATCH | **ADMIN** | 非 ADMIN → 403 `GUARDIAN-403`，fail-closed 在改池之前（403 后档案目录不得出现目标档） |
| overview / runs / runs/{id} / runs/{id}/events / config GET / lab/report | 登录即可 | 共享分析态（同 `/api/ai/reports` 公共只读面口径）；run 本身已按 userId 隔离（GUARDIAN-NF 404 谓词） |
| 挖掘发布旁路 `onPublished` → mining_gate 基线 | 登录即可（**有意不设门**） | 挖掘是普通用户功能，发布成功建基线是票09 系统行为（幂等、不覆盖历史）；后续 drop/rerun 仍须 ADMIN |

单用户部署（当前唯一形态）下 ADMIN 与功能用户同体，桌面页面无感知差异；前端未做角色隐藏，非 ADMIN 操作会得到 403 文案 toast。

### 2.16 模拟盘 Paper Trading（.scratch/paper/，2026-11-12 真做）

路由前缀 `/api/paper`（类型镜像 api.ts:1210-1385/5011-5089）。**用户隔离**：上游单实例全局账本；本仓账本根 `user_data/paper/{userId}/accounts/{accountId}/`，同一 `?account=` 跨用户互不可见。账本事实源 = append-only `fills.jsonl` + 全量回放（现金/持仓唯一权威；positions.json 只是物化缓存）。成交定价只用原始价（kline_daily/kline_etf_daily raw OHLC；绝不用 enriched 前复权视图）。T+1 可卖按买批次日期现算（不读物化缓存）；涨跌停按板别前缀限幅（创业板/科创板 20%、北交所 30%、其余/ETF 10%）；费用 = 滑点(不利方向, 4位) + 佣金(max(额×率, 5元)) + 印花税(仅卖出)；结算价印时间闸（next_open 09:30 / close·market 15:00，同日之后下单不成交不计顺延——无前视成交）。舍入 = Python round 同构（二进制展开 HALF_EVEN）。

- `GET /api/paper/accounts` → `{accounts:[{id,name,status,initial_cash,cash,latest_nav,created_at}]}`
- `GET /api/paper/account?account=` → `{account: PaperAccount|null}`；非法账户 id 400
- `POST /api/paper/account` — 体 `{initial_cash(必填>0), name?, commission_pct?=0.00025, stamp_tax_pct?=0.001, slippage_bps?=5.0, queue_limit_orders?=false}` → `{account}`；幂等（已存在不覆盖）
- `DELETE /api/paper/account?force=&account=` → fail-closed：持仓/挂单非空且 !force → 400（文案含 "force"）；不存在 404 → `{ok, deleted, holdings, pending_orders}`
- `GET /api/paper/overview?account=` → 未建 `{initialized:false, account_id}`；已建 overview 九键 + `fees` 三键；当日真实快照在位且账户 active → `estimating:true`
- `POST /api/paper/orders?account=` — 体 `{symbol, side(buy|sell), qty|amount 二选一, order_type?(market|next_open|close), ref_price?}` → `{order}` 16 键；amount 模式无参考价 400（不造数）；ETF 即时单自动转 next_open
- `GET /api/paper/orders?status=&account=` → `{orders[]}`（created_at 降序）；`DELETE /api/paper/orders/{orderId}?account=` → 仅 pending 可撤（miss/非 pending 400）
- `GET /api/paper/trades?account=` → `{fills[]}`（seq 降序；fill/corp_action 行）
- `GET /api/paper/positions?account=` → `{holdings[], initialized}`；holding 九键（available_qty=T+1 现算）
- `GET /api/paper/nav?account=` → `{nav:[{date,cash,mv,nav,benchmark_close?}]}`（benchmark 仅真实读到 000300.SH 才有键，否则缺席）
- `GET /api/paper/stats?account=` → **裸对象** `{rounds, win_rate, profit_loss_ratio, avg_holding_days, realized_pnl, max_drawdown}`（无亏损/无净值 → null 不补零）
- `GET /api/paper/rounds?account=` → `{rounds[]}`（FIFO 配对）
- `GET /api/paper/compare` → `{accounts:[26键行]}`（壳账户排除；live_*/estimating 仅当日真实快照在位时非 null）
- `POST /api/paper/rebuild?account=` → `{symbols:n}`（台账回放重建物化 + 现金重置）
- `POST /api/paper/freeze?frozen=&account=` → `{account}`（未建 400）
- `POST /api/paper/settings?account=` — 体 `{queue_limit_orders?, commission_pct?∈[0,0.01], stamp_tax_pct?∈[0,0.05], slippage_bps?∈[0,200]}` → 部分合并；费用只影响后续成交
- `GET/POST /api/paper/auto_rules?account=`；`POST /api/paper/auto_rules/{ruleId}/enabled?enabled=&account=`（miss 404）；`DELETE /api/paper/auto_rules/{ruleId}?account=`（miss 404）——校验枚举：match_kind(strategy|rule)、side(buy|sell|auto，auto 仅 strategy)、size_mode(fixed_amount|pct_equity)、size_value>0（pct≤100）、order_type 三型、cooldown≥0、max_positions≥0（0=不限）
- `POST /api/paper/arena/batch_create` — 体 `{initial_cash, sources[1..20], name_prefix?, 费用三参?}` → `{created:[{account,name,rule_id}]}`（arena_ 前缀服务端生成；全校验通过才落盘，任一非法 400 零写入）
- 执行通道（`.scratch/paper-exec/`，2026-11-13 真做，撤 2026-11-12 的 400 拒绝面）：
  `GET /api/custom/paper-execution/bindings` → `{bindings:[{account,name,enabled,status,message}]}`（损坏状态出占位行）；
  `GET /state?account=` → `{binding|null}`（differences 注入）；
  `POST /preview` — 体 Source `{strategy_id|candidate_id|config 三选一, label?}` → `{snapshot(16键冻结), revision(64hex), differences(5条)}`（**拒绝不钳制**：参数越界/未知键/ETF/minute/composite/position_policy/close fills → 409）；
  `PUT /binding?account=` — 体 `{source, revision(64hex), disable_legacy?=false}` → `{binding}`（前置：零持仓零挂单/外来订单/legacy 规则接管/费率一致/本金 isclose；事务回滚）；
  `POST /enabled?account=` — 体 `{enabled}` → `{binding}`（启用前 revision+账户复检）。
  状态机 waiting/running/paused/blocked；事件 `{at,symbol,side,reason,message,order_id}` cap 100；15s tick（门序：revision→账户→pre-open 卖单重提→盘中风控→日评估 ≥15:05+enriched 分区日确认）；幂等 source `strategy-exec:sha256(revision|bar|symbol|side|reason)[:24]:reason`；风控最高阈值优先（stop_loss/trailing_stop/trailing_take_profit/take_profit，新鲜 raw 价 ≤90s，T+1 抑制）。错误码 PAPER-EXEC-409（409 域冲突）/ PAPER-EXEC-503（503 执行器未就绪）。偏差：mined Python 候选与 csg_ 信号拒绝（无 Java 评估面）；风控 market 单当日 settle 成交；单进程 JVM 租约。

盘后结算挂 `PipelineCompletionListener`（管道成功 → 全用户 × 全账户 `settle_day`，幂等；缺行情顺延 >3 日过期；除权仅 adj_factor 有当日真实 ex_factor 的股票，同 symbol 同日一次；ETF 复权文件未建 → ETF 除权不动仓位）。

错误码：PAPER-NF 404（账户定位）、PAPER-NF-RULE 404（规则定位）、PAPER-001 400（参数/状态/撤单 miss）、PAPER-CONFLICT 400（冻结，上游同 400）、PAPER-EXEC-501 400。偏差登记见 `.scratch/paper/spec.md`（盘中 tick 成交 / paper_watch 合成规则 / alert 落库 / ETF 除权 / benchmark 编造 均不做）。

---

## 3. 完整性核对（Completeness verification）

**检索方法**：对 `frontend/src/lib/` 全部 `.ts/.tsx` 文件 grep 三类模式——请求 helper 调用 `request<` / `request(`、原生 `fetch(`、`new EventSource(`。含后端调用的文件共 8 个（api.ts、backtestTask.ts、miningTask.ts、optimizerTask.ts、walkforwardTask.ts、useQuoteStream.ts、minuteBatchIncremental.ts、reviewStore.ts）；`price-alerts.ts`、`aiReportStore.ts` 等其余 lib 文件经 grep 确认**不含**直接后端调用（均复用 `api.ts`）。未发现其他 URL 构造方式（无 axios、无独立 base URL helper）。

**调用点计数**：

| 文件 | request-helper 调用点 | 原生 fetch | EventSource |
|---|---|---|---|
| api.ts | 252（grep 命中 253 处含 1 处 helper 函数定义） | 6（1 处为 helper 内部实现 + 5 处 NDJSON 流端点） | 0 |
| backtestTask.ts | 0 | 2（SSE 预检 probe + strategy/cancel） | 1 |
| optimizerTask.ts | 0 | 1（optimize/cancel） | 1 |
| walkforwardTask.ts | 0 | 1（walkforward/cancel） | 1 |
| miningTask.ts | 0 | 0 | 1 |
| useQuoteStream.ts | 0 | 0 | 1 |
| minuteBatchIncremental.ts / reviewStore.ts | 0（仅复用 api 方法） | 0 | 0 |
| **合计** | **252** | **10** | **5** |

**唯一端点数**：本文目录共编目 **232 个唯一 method+path 端点**（含 1 个全局 SSE `/api/intraday/stream` 与 4 个任务 SSE 流端点、5 个 NDJSON POST 流端点）。`api.ts` 中多个前端方法共用同一端点（如 `screenerStrategies` 与 `strategyList` 共用 `GET /api/strategies`；`installPlugin`/`uninstallPlugin` 共用 `/api/settings/plugins/{name}/install` 的 POST/DELETE），已合并为单条目并在文中注明。

**防遗漏措施**：① request-helper 252 个调用点逐一归入目录（合并同端点后仍一一对应）；② 5 个 NDJSON fetch 与 5 个 EventSource URL 手工列出并核对；③ `grep -l` 扫描 lib 全目录确认无第 4 类调用方式。差异（调用点 266+ 处 vs 端点 232 个）全部由"多方法共用端点"与"helper 定义行"解释，无未编目调用点。

---

<!-- BEGIN: generated-endpoint-appendix（scripts/dev/gen-contract-appendix.py 生成，勿手改） -->

## 附录：端点目录（指针级，机器生成）

> 2026-11-16 契约对账（contract-doc-audit）落地：本目录是**全量**端点索引
> （方法 + 路径 + 所在控制器，含正文已展开者——本目录是唯一带控制器归属的
> 机械索引）；字段形状以控制器源码为准，语义叙事在正文与各里程碑偏差文档
> docs/m*-lightup-deviations.md。新增端点后运行
> `python -I scripts/dev/gen-contract-appendix.py` 刷新；CI 以
> `contract-doc-audit --check` 守线（后端有、正文与附录皆无 → 失败）。


### /api/abnormal（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/abnormal/intraday` | AbnormalTspController |
| `GET /api/abnormal/overview` | AbnormalTspController |

### /api/admin（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/admin/data-source/pool` | AdminDataSourceController |

### /api/ai（9）

| 条目 | 控制器 |
|---|---|
| `POST /api/ai/ping` | AiController |
| `GET /api/ai/reports` | ReportTspController |
| `GET /api/ai/reports/{}` | ReportTspController |
| `GET /api/ai/research/sessions` | ResearchTspController |
| `POST /api/ai/research/sessions` | ResearchTspController |
| `GET /api/ai/research/sessions/{}` | ResearchTspController |
| `POST /api/ai/research/sessions/{}/confirm` | ResearchTspController |
| `GET /api/ai/research/sessions/{}/events` | ResearchTspController |
| `POST /api/ai/research/sessions/{}/messages` | ResearchTspController |

### /api/alerts（4）

| 条目 | 控制器 |
|---|---|
| `DELETE /api/alerts` | AlertTspController |
| `GET /api/alerts` | AlertTspController |
| `POST /api/alerts/seed` | AlertTspController |
| `DELETE /api/alerts/{}` | AlertTspController |

### /api/analysis-menus（6）

| 条目 | 控制器 |
|---|---|
| `GET /api/analysis-menus` | SystemTspController |
| `POST /api/analysis-menus/reorder` | SettingsTabsTspController |
| `PUT /api/analysis-menus/reorder` | SystemTspController |
| `DELETE /api/analysis-menus/{}` | SettingsTabsTspController |
| `GET /api/analysis-menus/{}` | SettingsTabsTspController |
| `POST /api/analysis-menus/{}` | SettingsTabsTspController |

### /api/analysis-strategies（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/analysis-strategies` | AnalysisStrategyTspController |
| `GET /api/analysis-strategies/{}` | AnalysisStrategyTspController |

### /api/app（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/app/min-version` | AppVersionController |

### /api/auth（11）

| 条目 | 控制器 |
|---|---|
| `POST /api/auth/change-password` | AuthTspController |
| `POST /api/auth/login` | AuthController |
| `POST /api/auth/logout` | AuthController |
| `GET /api/auth/me` | AuthController |
| `POST /api/auth/register` | AuthController |
| `POST /api/auth/setup` | AuthTspController |
| `GET /api/auth/status` | AuthTspController |
| `GET /api/auth/token/devices` | AuthTokenController |
| `POST /api/auth/token/login` | AuthTokenController |
| `POST /api/auth/token/refresh` | AuthTokenController |
| `POST /api/auth/token/revoke` | AuthTokenController |

### /api/backtest（56）

| 条目 | 控制器 |
|---|---|
| `GET /api/backtest/candidates` | CandidateTspController |
| `POST /api/backtest/candidates` | CandidateTspController |
| `DELETE /api/backtest/candidates/{}` | CandidateTspController |
| `PATCH /api/backtest/candidates/{}` | CandidateTspController |
| `POST /api/backtest/factor/batch` | FactorBacktestTspController |
| `GET /api/backtest/factor/columns` | FactorBacktestTspController |
| `POST /api/backtest/factor/run` | FactorBacktestTspController |
| `POST /api/backtest/guardian/combinations/create` | GuardianTspController |
| `POST /api/backtest/guardian/combinations/scan` | GuardianTspController |
| `GET /api/backtest/guardian/config` | GuardianTspController |
| `PATCH /api/backtest/guardian/config` | GuardianTspController |
| `GET /api/backtest/guardian/overview` | GuardianTspController |
| `POST /api/backtest/guardian/run` | GuardianTspController |
| `GET /api/backtest/guardian/runs` | GuardianTspController |
| `GET /api/backtest/guardian/runs/{}` | GuardianTspController |
| `GET /api/backtest/guardian/runs/{}/events` | GuardianTspController |
| `POST /api/backtest/guardian/{}/adopt` | GuardianTspController |
| `POST /api/backtest/guardian/{}/drop` | GuardianTspController |
| `POST /api/backtest/guardian/{}/rerun` | GuardianTspController |
| `GET /api/backtest/lab/report` | GuardianTspController |
| `POST /api/backtest/mining/auto` | MiningTspController |
| `GET /api/backtest/mining/availability` | MiningTspController |
| `GET /api/backtest/mining/config` | MiningTspController |
| `PATCH /api/backtest/mining/config` | MiningTspController |
| `GET /api/backtest/mining/lock` | MiningLockTspController |
| `POST /api/backtest/mining/lock/force-release` | MiningLockTspController |
| `POST /api/backtest/mining/lock/recover` | MiningLockTspController |
| `GET /api/backtest/mining/runs` | MiningTspController |
| `POST /api/backtest/mining/runs` | MiningTspController |
| `GET /api/backtest/mining/runs/{}` | MiningTspController |
| `POST /api/backtest/mining/runs/{}/cancel` | MiningTspController |
| `POST /api/backtest/mining/runs/{}/candidates/{}/promote` | MiningTspController |
| `POST /api/backtest/mining/runs/{}/candidates/{}/publish` | MiningTspController |
| `GET /api/backtest/mining/runs/{}/events` | MiningTspController |
| `GET /api/backtest/mining/runs/{}/result` | MiningTspController |
| `POST /api/backtest/optimize-robust/cancel` | BacktestTspController |
| `GET /api/backtest/optimize-robust/preview` | BacktestTspController |
| `GET /api/backtest/optimize-robust/stream` | BacktestTspController |
| `GET /api/backtest/position-policies` | SettingsTabsTspController |
| `POST /api/backtest/position-policies` | SettingsTabsTspController |
| `GET /api/backtest/position-policies/templates` | SettingsTabsTspController |
| `POST /api/backtest/position-policies/validate` | SettingsTabsTspController |
| `DELETE /api/backtest/position-policies/{}` | SettingsTabsTspController |
| `GET /api/backtest/position-policies/{}` | SettingsTabsTspController |
| `POST /api/backtest/run` | BacktestTspController |
| `GET /api/backtest/runs` | BacktestTspController |
| `GET /api/backtest/runs/{}` | BacktestTspController |
| `GET /api/backtest/status` | BacktestTspController |
| `POST /api/backtest/strategy/cancel` | BacktestTspController |
| `GET /api/backtest/strategy/evidence` | BacktestTspController |
| `POST /api/backtest/strategy/run` | BacktestTspController |
| `GET /api/backtest/strategy/runs/{}/evidence` | BacktestTspController |
| `GET /api/backtest/strategy/stream` | BacktestTspController |
| `POST /api/backtest/walkforward/cancel` | BacktestTspController |
| `GET /api/backtest/walkforward/preview` | BacktestTspController |
| `GET /api/backtest/walkforward/stream` | BacktestTspController |

### /api/capabilities（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/capabilities` | SystemTspController |
| `POST /api/capabilities/redetect` | SystemTspController |

### /api/chart-indicators（6）

| 条目 | 控制器 |
|---|---|
| `POST /api/chart-indicators/compile` | ChartIndicatorsTspController |
| `POST /api/chart-indicators/evaluate` | ChartIndicatorsTspController |
| `POST /api/chart-indicators/export` | ChartIndicatorsTspController |
| `POST /api/chart-indicators/import` | ChartIndicatorsTspController |
| `GET /api/chart-indicators/library` | ChartIndicatorsTspController |
| `PUT /api/chart-indicators/library` | ChartIndicatorsTspController |

### /api/config-backup（3）

| 条目 | 控制器 |
|---|---|
| `POST /api/config-backup/apply` | SettingsTabsTspController |
| `GET /api/config-backup/export` | SettingsTabsTspController |
| `POST /api/config-backup/inspect` | SettingsTabsTspController |

### /api/custom（14）

| 条目 | 控制器 |
|---|---|
| `POST /api/custom/assistant/actions/{}/decision` | AssistantTspController |
| `POST /api/custom/assistant/chat` | AssistantTspController |
| `GET /api/custom/assistant/sessions` | AssistantTspController |
| `PUT /api/custom/assistant/sessions` | AssistantTspController |
| `GET /api/custom/assistant/status` | AssistantTspController |
| `GET /api/custom/assistant/suggests` | AssistantTspController |
| `PUT /api/custom/paper-execution/binding` | PaperExecutionTspController |
| `GET /api/custom/paper-execution/bindings` | PaperExecutionTspController |
| `POST /api/custom/paper-execution/enabled` | PaperExecutionTspController |
| `POST /api/custom/paper-execution/preview` | PaperExecutionTspController |
| `GET /api/custom/paper-execution/state` | PaperExecutionTspController |
| `POST /api/custom/source-packages/inspect` | SettingsTabsTspController |
| `POST /api/custom/source-packages/install` | SettingsTabsTspController |
| `POST /api/custom/source-packages/{}/manage` | CapabilityGapsTspController |

### /api/custom-signals（7）

| 条目 | 控制器 |
|---|---|
| `GET /api/custom-signals` | CustomSignalTspController |
| `POST /api/custom-signals` | CustomSignalTspController |
| `POST /api/custom-signals/ai/generate` | CustomSignalTspController |
| `GET /api/custom-signals/options` | CustomSignalTspController |
| `DELETE /api/custom-signals/{}` | CustomSignalTspController |
| `POST /api/custom-signals/{}/archive` | CustomSignalTspController |
| `POST /api/custom-signals/{}/unarchive` | CustomSignalTspController |

### /api/data（17）

| 条目 | 控制器 |
|---|---|
| `GET /api/data/adjustment/discrepancies` | AdjustmentController |
| `POST /api/data/adjustment/sync` | AdjustmentController |
| `POST /api/data/clear` | SystemTspController |
| `POST /api/data/dump/import` | DumpImportController |
| `GET /api/data/dump/progress` | DumpImportController |
| `GET /api/data/integrity` | DataIntegrityTspController |
| `POST /api/data/integrity/repair` | DataIntegrityTspController |
| `POST /api/data/integrity/scan` | DataIntegrityTspController |
| `GET /api/data/pipeline/jobs` | PipelineController |
| `POST /api/data/pipeline/{}/rerun` | PipelineController |
| `GET /api/data/quality/latest` | QualityController |
| `POST /api/data/refresh-cache` | SystemTspController |
| `GET /api/data/schema/{}` | DataTspController |
| `GET /api/data/status` | DataTspController |
| `POST /api/data/valuations/refresh` | ValuationAdminController |
| `GET /api/data/version` | SystemTspController |
| `GET /api/data/workload` | DataTspController |

### /api/decision-signals（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/decision-signals` | DecisionSignalTspController |
| `POST /api/decision-signals/evaluate` | DecisionSignalTspController |

### /api/definitions（7）

| 条目 | 控制器 |
|---|---|
| `GET /api/definitions` | SettingsTabsTspController |
| `GET /api/definitions/resources` | SettingsTabsTspController |
| `POST /api/definitions/resources/apply` | SettingsTabsTspController |
| `POST /api/definitions/resources/export` | SettingsTabsTspController |
| `POST /api/definitions/resources/export/preview` | SettingsTabsTspController |
| `POST /api/definitions/resources/inspect` | SettingsTabsTspController |
| `POST /api/definitions/smoke` | SettingsTabsTspController |

### /api/devices（1）

| 条目 | 控制器 |
|---|---|
| `POST /api/devices/register` | DeviceController |

### /api/engine-extension-packages（5）

| 条目 | 控制器 |
|---|---|
| `GET /api/engine-extension-packages` | EngineLicensesTspController |
| `POST /api/engine-extension-packages/pro-dynamic/uninstall` | EngineLicensesTspController |
| `POST /api/engine-extension-packages/stage` | EngineLicensesTspController |
| `POST /api/engine-extension-packages/{}/license` | EngineLicensesTspController |
| `POST /api/engine-extension-packages/{}/switch` | EngineLicensesTspController |

### /api/engine-jobs（22）

| 条目 | 控制器 |
|---|---|
| `GET /api/engine-jobs` | EngineJobsTspController |
| `POST /api/engine-jobs` | EngineJobsTspController |
| `GET /api/engine-jobs/inputs` | EngineJobsTspController |
| `POST /api/engine-jobs/inputs/price-variants` | EngineJobsTspController |
| `POST /api/engine-jobs/preview` | EngineJobsTspController |
| `GET /api/engine-jobs/price-views` | EngineJobsTspController |
| `GET /api/engine-jobs/schedules` | EngineJobsTspController |
| `POST /api/engine-jobs/schedules` | EngineJobsTspController |
| `GET /api/engine-jobs/schedules/calendar-presets` | EngineJobsTspController |
| `GET /api/engine-jobs/schedules/schema` | EngineJobsTspController |
| `GET /api/engine-jobs/schedules/{}` | EngineJobsTspController |
| `GET /api/engine-jobs/schedules/{}/calendar` | EngineJobsTspController |
| `GET /api/engine-jobs/schedules/{}/deliveries` | EngineJobsTspController |
| `POST /api/engine-jobs/schedules/{}/enabled` | EngineJobsTspController |
| `GET /api/engine-jobs/schema` | EngineJobsTspController |
| `GET /api/engine-jobs/{}` | EngineJobsTspController |
| `POST /api/engine-jobs/{}/cancel` | EngineJobsTspController |
| `GET /api/engine-jobs/{}/plan` | EngineJobsTspController |
| `GET /api/engine-jobs/{}/reports/{}` | EngineJobsTspController |
| `GET /api/engine-jobs/{}/results/{}.zip` | EngineJobsTspController |
| `POST /api/engine-jobs/{}/retry` | EngineJobsTspController |
| `GET /api/engine-jobs/{}/snapshots/{}` | EngineJobsTspController |

### /api/engine-licenses（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/engine-licenses` | EngineLicensesTspController |
| `POST /api/engine-licenses/identity` | EngineLicensesTspController |

### /api/etf（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/etf/board` | EtfBoardController |

### /api/events（5）

| 条目 | 控制器 |
|---|---|
| `POST /api/events` | EventController |
| `GET /api/events/calendar` | EventController |
| `GET /api/events/earnings` | EventController |
| `GET /api/events/{}` | EventController |
| `POST /api/events/{}/analyze` | EventController |

### /api/ext-data（26）

| 条目 | 控制器 |
|---|---|
| `GET /api/ext-data` | ExtDataTspController |
| `POST /api/ext-data` | ExtDataTspController |
| `GET /api/ext-data/collectors` | ExtDataTspController |
| `POST /api/ext-data/config/import` | ExtDataTspController |
| `POST /api/ext-data/config/inspect` | ExtDataTspController |
| `POST /api/ext-data/detect-fields` | ExtDataTspController |
| `POST /api/ext-data/detect-url` | ExtDataTspController |
| `POST /api/ext-data/presets/{}/fetch` | ExtDataTspController |
| `GET /api/ext-data/schema-all` | ExtDataTspController |
| `DELETE /api/ext-data/{}` | ExtDataTspController |
| `PUT /api/ext-data/{}` | ExtDataTspController |
| `GET /api/ext-data/{}/api-key` | ExtDataTspController |
| `PUT /api/ext-data/{}/api-key` | ExtDataTspController |
| `POST /api/ext-data/{}/backfill` | ExtDataTspController |
| `GET /api/ext-data/{}/config/export` | ExtDataTspController |
| `GET /api/ext-data/{}/dimension-intraday` | ExtDataTspController |
| `GET /api/ext-data/{}/dimension-members` | ExtDataTspController |
| `POST /api/ext-data/{}/fix-symbol` | ExtDataTspController |
| `POST /api/ext-data/{}/ingest` | ExtDataTspController |
| `PUT /api/ext-data/{}/pull` | ExtDataTspController |
| `POST /api/ext-data/{}/pull/run` | ExtDataTspController |
| `POST /api/ext-data/{}/pull/test` | ExtDataTspController |
| `GET /api/ext-data/{}/rows` | ExtDataTspController |
| `GET /api/ext-data/{}/series` | ExtDataTspController |
| `POST /api/ext-data/{}/upload` | ExtDataTspController |
| `GET /api/ext-data/{}/values` | ExtDataTspController |

### /api/ext-pages（9）

| 条目 | 控制器 |
|---|---|
| `GET /api/ext-pages` | SettingsTabsTspController |
| `POST /api/ext-pages/import-source` | SettingsTabsTspController |
| `POST /api/ext-pages/import-source/from-project` | SettingsTabsTspController |
| `GET /api/ext-pages/import-source/namespaces` | SettingsTabsTspController |
| `POST /api/ext-pages/upload` | SettingsTabsTspController |
| `DELETE /api/ext-pages/{}` | SettingsTabsTspController |
| `GET /api/ext-pages/{}/bundle.js` | CapabilityGapsTspController |
| `PUT /api/ext-pages/{}/enabled` | SettingsTabsTspController |
| `PUT /api/ext-pages/{}/manifest` | SettingsTabsTspController |

### /api/extension-packages（5）

| 条目 | 控制器 |
|---|---|
| `GET /api/extension-packages` | SettingsTabsTspController |
| `POST /api/extension-packages` | CapabilityGapsTspController |
| `POST /api/extension-packages/frontend` | SettingsTabsTspController |
| `POST /api/extension-packages/install` | SettingsTabsTspController |
| `POST /api/extension-packages/{}/manage` | SettingsTabsTspController |

### /api/extensions（10）

| 条目 | 控制器 |
|---|---|
| `DELETE /api/extensions/{}` | ExtensionsTspController |
| `GET /api/extensions/{}` | ExtensionsTspController |
| `PATCH /api/extensions/{}` | ExtensionsTspController |
| `POST /api/extensions/{}` | ExtensionsTspController |
| `PUT /api/extensions/{}` | ExtensionsTspController |
| `DELETE /api/extensions/{}/**` | ExtensionsTspController |
| `GET /api/extensions/{}/**` | ExtensionsTspController |
| `PATCH /api/extensions/{}/**` | ExtensionsTspController |
| `POST /api/extensions/{}/**` | ExtensionsTspController |
| `PUT /api/extensions/{}/**` | ExtensionsTspController |

### /api/factors（11）

| 条目 | 控制器 |
|---|---|
| `GET /api/factors` | FactorTspController |
| `POST /api/factors/composite` | FactorTspController |
| `POST /api/factors/custom` | FactorTspController |
| `DELETE /api/factors/custom/{}` | FactorTspController |
| `POST /api/factors/custom/{}/archive` | FactorTspController |
| `POST /api/factors/custom/{}/group` | FactorTspController |
| `POST /api/factors/custom/{}/status` | FactorTspController |
| `POST /api/factors/custom/{}/unarchive` | FactorTspController |
| `POST /api/factors/custom/{}/update` | FactorTspController |
| `POST /api/factors/trial` | FactorTspController |
| `POST /api/factors/validate` | FactorTspController |

### /api/financials（11）

| 条目 | 控制器 |
|---|---|
| `POST /api/financials/analyze` | AiAnalyzeTspController |
| `GET /api/financials/balance-sheet` | ReportsRegimeTspController |
| `GET /api/financials/cash-flow` | ReportsRegimeTspController |
| `GET /api/financials/income` | ReportsRegimeTspController |
| `GET /api/financials/metrics` | ReportsRegimeTspController |
| `GET /api/financials/reports` | ReportsRegimeTspController |
| `POST /api/financials/reports` | ReportsRegimeTspController |
| `DELETE /api/financials/reports/{}` | ReportsRegimeTspController |
| `GET /api/financials/shares` | ReportsRegimeTspController |
| `GET /api/financials/status` | ReportsRegimeTspController |
| `POST /api/financials/sync/{}` | ReportsRegimeTspController |

### /api/fund（4）

| 条目 | 控制器 |
|---|---|
| `GET /api/fund/holdings` | FundController |
| `GET /api/fund/nav` | FundController |
| `GET /api/fund/profile` | FundController |
| `GET /api/fund/snapshot` | FundController |

### /api/futures（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/futures/if-brief` | FuturesTspController |

### /api/health（1）

| 条目 | 控制器 |
|---|---|
| `GET /health` | SystemTspController |

### /api/heatmap（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/heatmap/sectors` | HeatmapController |

### /api/import-center（3）

| 条目 | 控制器 |
|---|---|
| `POST /api/import-center/inspect` | SettingsTabsTspController |
| `POST /api/import-center/page` | SettingsTabsTspController |
| `POST /api/import-center/project` | SettingsTabsTspController |

### /api/index（4）

| 条目 | 控制器 |
|---|---|
| `GET /api/index/daily` | IndexTspController |
| `GET /api/index/minute` | IndexTspController |
| `POST /api/index/sync_daily` | IndexTspController |
| `POST /api/index/sync_instruments` | IndexTspController |

### /api/intraday（7）

| 条目 | 控制器 |
|---|---|
| `GET /api/intraday/data-versions` | IntradayTspController |
| `GET /api/intraday/indices` | IntradayTspController |
| `POST /api/intraday/refresh` | IntradayTspController |
| `GET /api/intraday/status` | IntradayTspController |
| `GET /api/intraday/stream` | IntradayTspController |
| `DELETE /api/intraday/subscriptions/{}` | CapabilityGapsTspController |
| `PUT /api/intraday/subscriptions/{}` | CapabilityGapsTspController |

### /api/kline（18）

| 条目 | 控制器 |
|---|---|
| `POST /api/kline/clear_minute` | SystemTspController |
| `GET /api/kline/daily` | KlineTspController |
| `POST /api/kline/daily-batch` | KlineTspController |
| `GET /api/kline/daily/latest` | KlineTspController |
| `POST /api/kline/extend_history` | SystemTspController |
| `POST /api/kline/instruments/names` | KlineTspController |
| `GET /api/kline/instruments/search` | KlineTspController |
| `GET /api/kline/minute` | KlineTspController |
| `POST /api/kline/minute-batch` | KlineTspController |
| `GET /api/kline/minute-gaps` | KlineTspController |
| `GET /api/kline/minute-range` | KlineTspController |
| `POST /api/kline/rebuild_enriched` | SystemTspController |
| `POST /api/kline/reload_minute_day` | SystemTspController |
| `POST /api/kline/repair_daily` | SystemTspController |
| `POST /api/kline/repair_minute_gaps` | KlineTspController |
| `POST /api/kline/sync` | KlineTspController |
| `POST /api/kline/sync_minute` | SystemTspController |
| `POST /api/kline/sync_minute_single` | SystemTspController |

### /api/knowledge（3）

| 条目 | 控制器 |
|---|---|
| `GET /api/knowledge/entries` | KnowledgeController |
| `GET /api/knowledge/entries/{}` | KnowledgeController |
| `PUT /api/knowledge/entries/{}/conclusion` | KnowledgeController |

### /api/lots（3）

| 条目 | 控制器 |
|---|---|
| `GET /api/lots` | LotTspController |
| `POST /api/lots` | LotTspController |
| `DELETE /api/lots/{}` | LotTspController |

### /api/m（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/m` | MobileRootController |

### /api/market（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/market/indicators` | MarketController |
| `GET /api/market/indicators/latest` | MarketController |

### /api/market-recap（8）

| 条目 | 控制器 |
|---|---|
| `POST /api/market-recap/analyze` | AiAnalyzeTspController |
| `GET /api/market-recap/auction-benchmark` | MarketRecapTspController |
| `GET /api/market-recap/dragon-tiger` | MarketRecapTspController |
| `POST /api/market-recap/midday` | AiAnalyzeTspController |
| `POST /api/market-recap/premarket` | AiAnalyzeTspController |
| `GET /api/market-recap/reports` | ReportsRegimeTspController |
| `POST /api/market-recap/reports` | ReportsRegimeTspController |
| `DELETE /api/market-recap/reports/{}` | ReportsRegimeTspController |

### /api/monitor-rules（7）

| 条目 | 控制器 |
|---|---|
| `GET /api/monitor-rules` | MonitorTspController |
| `POST /api/monitor-rules` | MonitorTspController |
| `GET /api/monitor-rules/options` | MonitorTspController |
| `POST /api/monitor-rules/seed` | MonitorTspController |
| `POST /api/monitor-rules/test-ladder` | MonitorTspController |
| `POST /api/monitor-rules/trigger-ladder` | MonitorTspController |
| `DELETE /api/monitor-rules/{}` | MonitorTspController |

### /api/overview（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/overview/market` | OverviewTspController |
| `GET /api/overview/sector-flow` | OverviewTspController |

### /api/pages-admin（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/pages-admin/backups/{}` | SettingsTabsTspController |
| `DELETE /api/pages-admin/source-extensions/{}` | SettingsTabsTspController |

### /api/paper（22）

| 条目 | 控制器 |
|---|---|
| `DELETE /api/paper/account` | PaperTspController |
| `GET /api/paper/account` | PaperTspController |
| `POST /api/paper/account` | PaperTspController |
| `GET /api/paper/accounts` | PaperTspController |
| `POST /api/paper/arena/batch_create` | PaperTspController |
| `GET /api/paper/auto_rules` | PaperTspController |
| `POST /api/paper/auto_rules` | PaperTspController |
| `DELETE /api/paper/auto_rules/{}` | PaperTspController |
| `POST /api/paper/auto_rules/{}/enabled` | PaperTspController |
| `GET /api/paper/compare` | PaperTspController |
| `POST /api/paper/freeze` | PaperTspController |
| `GET /api/paper/nav` | PaperTspController |
| `GET /api/paper/orders` | PaperTspController |
| `POST /api/paper/orders` | PaperTspController |
| `DELETE /api/paper/orders/{}` | PaperTspController |
| `GET /api/paper/overview` | PaperTspController |
| `GET /api/paper/positions` | PaperTspController |
| `POST /api/paper/rebuild` | PaperTspController |
| `GET /api/paper/rounds` | PaperTspController |
| `POST /api/paper/settings` | PaperTspController |
| `GET /api/paper/stats` | PaperTspController |
| `GET /api/paper/trades` | PaperTspController |

### /api/pipeline（5）

| 条目 | 控制器 |
|---|---|
| `POST /api/pipeline/adj-factor/run` | PipelineTspController |
| `GET /api/pipeline/jobs` | PipelineTspController |
| `GET /api/pipeline/jobs/{}` | PipelineTspController |
| `POST /api/pipeline/jobs/{}/cancel` | PipelineTspController |
| `POST /api/pipeline/run` | PipelineTspController |

### /api/regime（8）

| 条目 | 控制器 |
|---|---|
| `GET /api/regime/coverage` | ReportsRegimeTspController |
| `GET /api/regime/history` | RegimeTspController |
| `GET /api/regime/latest` | RegimeTspController |
| `GET /api/regime/mainline` | CapabilityGapsTspController |
| `POST /api/regime/mainline/recompute` | ReportsRegimeTspController |
| `GET /api/regime/phases` | RegimeTspController |
| `POST /api/regime/recompute` | RegimeTspController |
| `GET /api/regime/states` | RegimeTspController |

### /api/research-artifacts（4）

| 条目 | 控制器 |
|---|---|
| `GET /api/research-artifacts` | ResearchArtifactTspController |
| `POST /api/research-artifacts` | ResearchArtifactTspController |
| `GET /api/research-artifacts/{}` | ResearchArtifactTspController |
| `GET /api/research-artifacts/{}/export` | ResearchArtifactTspController |

### /api/retrospect（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/retrospect` | RetrospectTspController |

### /api/rps（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/rps/rotation` | RpsTspController |
| `POST /api/rps/rotation-analyze` | AiAnalyzeTspController |

### /api/screener（12）

| 条目 | 控制器 |
|---|---|
| `GET /api/screener/cached` | ScreenerTspController |
| `GET /api/screener/cached-result/{}` | ScreenerTspController |
| `GET /api/screener/cached-summary` | ScreenerTspController |
| `GET /api/screener/hit-stats` | ScreenerTspController |
| `POST /api/screener/hit-stats/settle` | ScreenerTspController |
| `GET /api/screener/limit-ladder` | ScreenerTspController |
| `GET /api/screener/market-snapshot` | ScreenerTspController |
| `POST /api/screener/run` | ScreenerTspController |
| `POST /api/screener/run_all` | ScreenerTspController |
| `POST /api/screener/run_preset` | ScreenerTspController |
| `GET /api/screener/strategies` | ScreenerTspController |
| `GET /api/screener/trading-dates` | ScreenerTspController |

### /api/sector-rotation（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/sector-rotation` | SectorRotationTspController |

### /api/settings（75）

| 条目 | 控制器 |
|---|---|
| `GET /api/settings` | SystemTspController |
| `DELETE /api/settings/ai` | SystemTspController |
| `GET /api/settings/ai` | SystemTspController |
| `POST /api/settings/ai` | SystemTspController |
| `GET /api/settings/ai/sponsor-models` | SettingsTabsTspController |
| `POST /api/settings/ai/test` | SystemTspController |
| `GET /api/settings/api-tokens` | SettingsTabsTspController |
| `POST /api/settings/api-tokens` | SettingsTabsTspController |
| `DELETE /api/settings/api-tokens/{}` | SettingsTabsTspController |
| `GET /api/settings/capability-matrix` | SystemTspController |
| `GET /api/settings/data-sources` | SystemTspController |
| `POST /api/settings/data-sources` | SettingsTabsTspController |
| `POST /api/settings/data-sources/reload` | SystemTspController |
| `POST /api/settings/data-sources/test` | SystemTspController |
| `DELETE /api/settings/data-sources/{}` | SettingsTabsTspController |
| `GET /api/settings/data-sources/{}` | SettingsTabsTspController |
| `POST /api/settings/datasources` | DataSourceController |
| `GET /api/settings/datasources/list` | DataSourceController |
| `PUT /api/settings/datasources/routing` | DataSourceController |
| `GET /api/settings/datasources/routing/effective` | DataSourceController |
| `GET /api/settings/datasources/routing/list` | DataSourceController |
| `DELETE /api/settings/datasources/routing/{}` | DataSourceController |
| `DELETE /api/settings/datasources/{}` | DataSourceController |
| `PUT /api/settings/datasources/{}` | DataSourceController |
| `POST /api/settings/datasources/{}/donate` | DataSourceController |
| `POST /api/settings/datasources/{}/probe` | DataSourceController |
| `GET /api/settings/emotion-score/config` | SettingsTabsTspController |
| `PUT /api/settings/emotion-score/config` | SettingsTabsTspController |
| `GET /api/settings/endpoints` | SystemTspController |
| `POST /api/settings/llm` | LlmConfigController |
| `GET /api/settings/llm/list` | LlmConfigController |
| `DELETE /api/settings/llm/{}` | LlmConfigController |
| `PUT /api/settings/llm/{}` | LlmConfigController |
| `POST /api/settings/llm/{}/test` | LlmConfigController |
| `GET /api/settings/minute-refresh/status` | SystemTspController |
| `POST /api/settings/notify/channels` | NotifyChannelController |
| `GET /api/settings/notify/channels/list` | NotifyChannelController |
| `DELETE /api/settings/notify/channels/{}` | NotifyChannelController |
| `PUT /api/settings/notify/channels/{}` | NotifyChannelController |
| `POST /api/settings/notify/channels/{}/test` | NotifyChannelController |
| `PUT /api/settings/notify/routes` | NotifyRouteController |
| `GET /api/settings/notify/routes/list` | NotifyRouteController |
| `DELETE /api/settings/notify/routes/{}` | NotifyRouteController |
| `POST /api/settings/onboarding/complete` | SettingsTabsTspController |
| `POST /api/settings/plugin-key` | SystemTspController |
| `DELETE /api/settings/plugin-key/{}` | SettingsTabsTspController |
| `DELETE /api/settings/plugins/{}/install` | SettingsTabsTspController |
| `POST /api/settings/plugins/{}/install` | SettingsTabsTspController |
| `GET /api/settings/preferences` | SystemTspController |
| `GET /api/settings/preferences/auction-strategy-window` | SystemTspController |
| `GET /api/settings/preferences/limit-ladder-monitor/run` | SystemTspController |
| `POST /api/settings/preferences/limit-ladder-monitor/run` | SystemTspController |
| `GET /api/settings/preferences/quote-interval` | SystemTspController |
| `GET /api/settings/preferences/screener-result-columns` | SystemTspController |
| `GET /api/settings/preferences/watchlist-columns` | SystemTspController |
| `POST /api/settings/preferences/webhook-test` | SystemTspController |
| `GET /api/settings/preferences/{}` | SystemTspController |
| `PUT /api/settings/preferences/{}` | SystemTspController |
| `POST /api/settings/push/subscribe` | PushController |
| `GET /api/settings/push/subscriptions` | PushController |
| `POST /api/settings/push/test` | PushController |
| `GET /api/settings/push/vapid-public` | PushController |
| `GET /api/settings/resolved/{}` | SettingController |
| `GET /api/settings/secrets/{}` | SettingController |
| `PUT /api/settings/secrets/{}` | SettingController |
| `GET /api/settings/sound-packs` | SettingsTabsTspController |
| `POST /api/settings/sound-packs` | SettingsTabsTspController |
| `DELETE /api/settings/sound-packs/{}` | SettingsTabsTspController |
| `GET /api/settings/sound-packs/{}/file` | SettingsTabsTspController |
| `POST /api/settings/switch_endpoint` | SettingsTabsTspController |
| `POST /api/settings/test_endpoint` | SettingsTabsTspController |
| `DELETE /api/settings/tickflow-key` | SettingsTabsTspController |
| `POST /api/settings/tickflow-key` | SystemTspController |
| `DELETE /api/settings/user/{}` | SettingController |
| `PUT /api/settings/user/{}` | SettingController |

### /api/stock（1）

| 条目 | 控制器 |
|---|---|
| `GET /api/stock/detail` | StockDetailTspController |

### /api/stock-analysis（5）

| 条目 | 控制器 |
|---|---|
| `POST /api/stock-analysis/analyze` | AiAnalyzeTspController |
| `GET /api/stock-analysis/levels` | StockLevelsTspController |
| `GET /api/stock-analysis/reports` | ReportsRegimeTspController |
| `POST /api/stock-analysis/reports` | ReportsRegimeTspController |
| `DELETE /api/stock-analysis/reports/{}` | ReportsRegimeTspController |

### /api/strategies（20）

| 条目 | 控制器 |
|---|---|
| `GET /api/strategies` | StrategyTspController |
| `POST /api/strategies/ai/iterate` | StrategyTspController |
| `POST /api/strategies/ai/save` | StrategyTspController |
| `GET /api/strategies/ai/status` | SystemTspController |
| `POST /api/strategies/ai/test` | StrategyTspController |
| `POST /api/strategies/build` | StrategyTspController |
| `POST /api/strategies/build/stream` | StrategyTspController |
| `POST /api/strategies/code/save` | StrategyTspController |
| `POST /api/strategies/code/validate` | StrategyTspController |
| `POST /api/strategies/composite/save` | StrategyTspController |
| `PATCH /api/strategies/config` | StrategyTspController |
| `POST /api/strategies/config` | StrategyTspController |
| `DELETE /api/strategies/config/{}` | StrategyTspController |
| `POST /api/strategies/reload` | StrategyTspController |
| `POST /api/strategies/run` | StrategyTspController |
| `POST /api/strategies/run-all` | StrategyTspController |
| `DELETE /api/strategies/{}` | StrategyTspController |
| `GET /api/strategies/{}` | StrategyTspController |
| `POST /api/strategies/{}/publish` | StrategyTspController |
| `GET /api/strategies/{}/source` | StrategyTspController |

### /api/strategy-pool（12）

| 条目 | 控制器 |
|---|---|
| `GET /api/strategy-pool` | StrategyPoolTspController |
| `PUT /api/strategy-pool/entries` | StrategyPoolTspController |
| `DELETE /api/strategy-pool/entries/{}` | StrategyPoolTspController |
| `POST /api/strategy-pool/entries/{}` | StrategyPoolTspController |
| `POST /api/strategy-pool/groups` | StrategyPoolTspController |
| `PUT /api/strategy-pool/groups/reorder` | StrategyPoolTspController |
| `DELETE /api/strategy-pool/groups/{}` | StrategyPoolTspController |
| `PUT /api/strategy-pool/groups/{}` | StrategyPoolTspController |
| `POST /api/strategy-pool/strategies/{}/archive` | StrategyPoolTspController |
| `POST /api/strategy-pool/strategies/{}/group` | StrategyPoolTspController |
| `DELETE /api/strategy-pool/strategies/{}/record` | StrategyPoolTspController |
| `POST /api/strategy-pool/strategies/{}/unarchive` | StrategyPoolTspController |

### /api/task-registry（4）

| 条目 | 控制器 |
|---|---|
| `GET /api/task-registry` | TaskRegistryTspController |
| `DELETE /api/task-registry/{}` | TaskRegistryTspController |
| `GET /api/task-registry/{}` | TaskRegistryTspController |
| `PUT /api/task-registry/{}` | TaskRegistryTspController |

### /api/track（11）

| 条目 | 控制器 |
|---|---|
| `GET /api/track/health` | TrackController |
| `GET /api/track/registrations` | TrackController |
| `POST /api/track/registrations` | TrackController |
| `DELETE /api/track/registrations/{}` | TrackController |
| `GET /api/track/registrations/{}` | TrackController |
| `GET /api/track/registrations/{}/equity` | TrackController |
| `GET /api/track/registrations/{}/health` | TrackController |
| `POST /api/track/registrations/{}/pause` | TrackController |
| `GET /api/track/registrations/{}/positions` | TrackController |
| `POST /api/track/registrations/{}/resume` | TrackController |
| `GET /api/track/registrations/{}/signals` | TrackController |

### /api/upgrade-guard（4）

| 条目 | 控制器 |
|---|---|
| `POST /api/upgrade-guard/dismiss-report` | UpgradeGuardTspController |
| `POST /api/upgrade-guard/restore` | UpgradeGuardTspController |
| `POST /api/upgrade-guard/scan` | UpgradeGuardTspController |
| `GET /api/upgrade-guard/status` | UpgradeGuardTspController |

### /api/upstream（2）

| 条目 | 控制器 |
|---|---|
| `GET /api/upstream/checkpoints` | UpstreamController |
| `POST /api/upstream/refresh` | UpstreamController |

### /api/watchlist（24）

| 条目 | 控制器 |
|---|---|
| `DELETE /api/watchlist` | WatchlistTspController |
| `GET /api/watchlist` | WatchlistTspController |
| `POST /api/watchlist` | WatchlistTspController |
| `POST /api/watchlist/batch` | WatchlistTspController |
| `GET /api/watchlist/enriched` | WatchlistTspController |
| `GET /api/watchlist/groups` | WatchlistTspController |
| `POST /api/watchlist/groups` | WatchlistTspController |
| `PUT /api/watchlist/groups/reorder` | WatchlistTspController |
| `DELETE /api/watchlist/groups/{}` | WatchlistTspController |
| `PUT /api/watchlist/groups/{}` | WatchlistTspController |
| `POST /api/watchlist/groups/{}/clear` | WatchlistTspController |
| `DELETE /api/watchlist/groups/{}/members/{}` | WatchlistTspController |
| `POST /api/watchlist/groups/{}/members/{}` | WatchlistTspController |
| `POST /api/watchlist/groups/{}/transfer` | WatchlistTspController |
| `POST /api/watchlist/import-codes` | WatchlistTspController |
| `POST /api/watchlist/import-csv` | WatchlistTspController |
| `POST /api/watchlist/import-image` | WatchlistTspController |
| `GET /api/watchlist/ocr-status` | WatchlistTspController |
| `POST /api/watchlist/prepare` | WatchlistTspController |
| `GET /api/watchlist/quotes` | WatchlistTspController |
| `DELETE /api/watchlist/{}` | WatchlistTspController |
| `PUT /api/watchlist/{}/group` | WatchlistTspController |
| `PUT /api/watchlist/{}/position` | WatchlistTspController |
| `POST /api/watchlist/{}/top` | WatchlistTspController |

<!-- END: generated-endpoint-appendix -->
