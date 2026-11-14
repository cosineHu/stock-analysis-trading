# M1 点亮偏差记录（票19）

- **日期**: 2026-09-06
- **关联**: 票 19（vendor 桌面前端点亮）、docs/api-contract.md v1、ADR-0006（双前端双契约）
- **范围**: 以 vendored TSP 前端（`external/tick-stock-panel/frontend`，上游 `e9359c4f`）为唯一前端、本后端为唯一后端点亮 M1 全链时，发现的每一处前后端契约偏差及其收口（后端对齐 = 直接实现；[M1-shim] = 契约形状默认值存根；[勘误] = 记录待后续里程碑处理，不改契约文档正文）。
- **验证**: `backend/start/src/test/java/com/cosine/stock/TspLightupFlowTest.java`（10 用例）+ `scripts/dev/e2e-lightup.mjs`（15 步留证，见 `.scratch/m0-m1-foundation/issues/19-e2e-lightup-evidence.log`）。

## A. 认证桥接（api-contract §1.3/§2.2）

TSP 原生为「单密码 + 服务端会话」；本系统为「用户名+密码」多用户 + Spring Security 会话（ADR-0006 统一认证链）。

| # | 端点 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| A1 | `POST /api/auth/login` | TSP 体仅 `{password}`；工作台为 `{username,password}`→COLA 信封。两形态共用同一路径映射，按请求体分流：有 `username` → COLA `SingleResponse<UserVO>`；仅 `password` → 以桥接账号 `app.auth.tsp-bridge-username`（默认 `admin`，application.yaml 可改）走**同一** `LoginQryExe` 登录链 + 会话，返回裸 `{ok:true}` | 后端对齐（`adapter.web.workbench.AuthController` + `SessionAuthenticator`） | — |
| A2 | `GET /api/auth/status` | TSP 语义 `configured`=后端是否已设密码。桥接口径：`configured` = 统一用户表非空（有账号即可登录）；`authenticated` = 会话有效 | 后端对齐（`adapter.web.tsp.AuthTspController`，匿名可访问） | — |
| A3 | `POST /api/auth/setup` | TSP「首次设密码」→ 桥接为：用户表为空时以桥接账号名注册统一账号（首用户自动 ADMIN，§9.2）并建立会话；已设（表非空）→ 400 | 后端对齐（`AuthTspController.setup`） | — |
| A4 | `POST /api/auth/logout` | TSP 期望 `{ok:true}`；实现为工作台端点，响应为 COLA 信封。TSP 前端不消费响应体，会话语义一致 | [勘误] 响应信封差异记录 | M2 可加 TSP 形状别名 |
| A5 | `POST /api/auth/change-password` | **已收口（复核更新）**：parity 清扫真实现——BCrypt 验旧换新 + 清锁定计数（AuthTspController） | [勘误] 已收口 | — |

## B. 启动关键 shim（§2.10 / §2.3，只读、契约形状默认值）

TSP 前端 Layout/路由守卫/告警组件启动即拉取以下端点，字段缺失会破坏首屏、SSE 刷新开关或误入 onboarding。均为只读 [M1-shim]，无持久化（写入型偏好端点全部未实现，见 E）。

| # | 端点 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| B1 | `GET /api/settings` | 返回 `SettingsState` 默认值；`onboarding_completed=true` 防守卫误跳引导页；`mode:"none"`/`tier_label:"local-m1"` | [M1-shim] `adapter.web.tsp.SystemTspController` | M2+ 接设置持久化 |
| B2 | `GET /api/settings/preferences` | 返回 `Preferences` 全字段默认值；`realtime_quotes_enabled=true`（Layout SSE 刷新开关）、`sse_refresh_pages={}`（前端语义=未显式关闭即刷新）、`nav_order=[]`（保持默认导航） | [M1-shim] 同上 | M2+ |
| B3 | `GET /api/settings/preferences/quote-interval` | `interval` 反映真实 `app.poll.interval-sec`；min/max 为常量 | [M1-shim] 同上 | M2+ |
| B4 | `GET /api/settings/minute-refresh/status` | 全量分钟落盘服务 M1 未建；恒 `available:false` + `gate_reason:"not_implemented_m1"` | [M1-shim] 同上 | M2+ |
| B5 | `GET /api/capabilities` | TickFlow 档位能力表在本地部署无意义；返回 `{label:"local-m1", capabilities:{}}` | [M1-shim] 同上 | M2+ |
| B6 | `GET /api/data/version` | 返回常量 `"0.1.0-m1"`（前端仅展示） | [M1-shim] 同上 | M2+ |
| B7 | `GET /health` | FastAPI 形状 `{status,version,mode}`；匿名可访问（探针语义） | [M1-shim] 同上 | — |

## C. K线/分时 M1 增量（§2.3，真实数据，本票新实现）

| # | 端点 | 说明 | 收口 |
|---|---|---|---|
| C1 | `GET /api/kline/daily/latest` | 本地最新分区一行为 `row`、`source:"live"`（本地口径的「当前已知最新」；非实时拉取）；无数据 `row:null, source:"none"`。SSE 焦点股增量合并（`useQuoteStream`）依赖此端点 | 后端对齐 |
| C2 | `POST /api/kline/daily-batch` | 逐标的查本地 Parquet，`{data:Record<sym,rows>}`；`days` 默认 12 | 后端对齐 |
| C3 | `GET /api/kline/minute` | 单标的单日分时：本地优先，未命中回源 TickFlow 落盘；`live` 参数兼容透传（行为一致，本地口径下无差异）；`prev_close`/`price_limit` 恒 null（M1 无复权/涨跌停数据面，契约允许 null） | 后端对齐 + [勘误] prev_close/price_limit 后续接数据面 |
| C4 | `GET /api/kline/minute-range` | 仅读本地分钟分区（`source:"local"|"none"`，不回源，对齐 TSP 语义）；`sessions[].prev_close` 恒 null（同上）；新增 `ParquetMinuteKlineRepository.partitionDatesDesc()` | 后端对齐 |
| C5 | `GET /api/kline/instruments/search`、`POST /api/kline/instruments/names` | 目录 = 个股日K最新分区 symbol 集 + **ETF/指数目录全量入册（2026-11-14 checkpoint §三十六）**（`TspInstrumentCatalog`，asset_type 如实标注）；name 经 instruments join 真名（缺位 symbol 兜底）；✅ **`asset_types` 过滤已落地**（缺省 stock 保持既有调用方行为，上游同语义——stock,etf 一并搜出） | 后端对齐 + [勘误] §三十六 翻面 | — |
| C6 | `GET /api/index/daily`、`GET /api/index/minute`、`GET /api/intraday/indices` | ✅ **daily 真做（2026-11-14 复核更新，checkpoint §三十三）**：/api/index/daily 直读 kline_index_daily + 指标查询面现算（上游同法）+ instruments_index 目录面（sync_instruments/sync_daily 端点 + 盘后管道 index-daily-sync 步）；**minute 诚实空面 = 上游对齐终态**（复核 2026-11-14 checkpoint §三十六：上游分钟表仅 kline_minute + kline_etf_minute，无指数分钟表——空面非缺位）；intraday/indices 实时面此前已接线 | [勘误] daily 已收口；minute 空 = 上游无此面 | — |
| C7 | §2.4 自选 watchlist 全族 | M1 未建；**后续已收口（复核更新）**——WatchlistTspController 全家族在位（m2 D3 行同步收口），自选页数据面可用 | [勘误] 已收口 | — |

## D. 错误信封（§1.2）

| # | 偏差 | 收口 |
|---|---|---|
| D1 | FastAPI 错误体读 `detail`/`message`；COLA 信封为 `errCode`/`errMessage`。`GlobalExceptionHandler` 在 COLA 字段之上**增量附加** `message`/`detail` 同值字段，TSP 前端错误 toast 直接可读；既有 COLA 消费方（断言 `errCode`/`errMessage`）不受影响 | 后端对齐 |

## E. 明确未实现（非点亮路径，全部 [M2+]/[later]，契约正文未改动）

- 写入型偏好端点（§2.10 PUT 族）、`POST /api/capabilities/redetect`、`/api/settings/*` 数据源管理族。
- 指数端点（C6）、watchlist 全族（C7）、`/api/kline/sync*` 维护任务族 [later]。
- §2.1 SSE 事件中 `strategy_results_updated`/`depth_updated`/`strategy_alert`/`review_progress`：监控/策略为 M3/M2，本后端仅推 `quotes_updated` 与心跳（票12 语义，未变）。

## F. 打包修正（非契约偏差，随本票发现修复）

- `backend/start/pom.xml`：`jackson-databind` 原声明为 `test` scope。Maven 最近优先规则使其整体替换 infrastructure 传递的 compile 依赖 → fat jar 缺 Jackson 2 databind，启动即 `NoClassDefFoundError`（Spring Web 7 仍探测 fasterxml 类）。改为默认 scope（注释说明），打包与测试共用 BOM 版本。

## G. 部署口径备注

- TSP 单密码桥接账号由 `app.auth.tsp-bridge-username`（默认 `admin`）指定；纯 TSP 部署的首次引导走 `POST /api/auth/setup`（= 注册该账号，首用户自动 ADMIN，§9.2）。
- E2E 演练参数（本地开发）：`--app.poll.trading-hours-gate=false --app.poll.trading-day-probe=false --app.poll.interval-sec=3` + 本地 mock TickFlow（`scripts/dev/mock-tickflow.mjs`）+ `app.data.tickflow.tier=pro`。生产**不得**关闭交易时段门控。
