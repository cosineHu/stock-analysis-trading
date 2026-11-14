# M4 点亮偏差记录（票11：回测/因子/跟踪链收口 + M4.5 拆分注记）

- **日期**: 2026-09-08
- **关联**: 票 11（E2E 点亮 + M4.5 注记 + 里程碑收口）、docs/api-contract.md §2.8、`docs/m3-lightup-deviations.md`（范本与 M3 先例）、`.scratch/m4-backtest-factors/issues/01..10`（各票「Comments」为本文档主要来源）、docs/adr/0007-java-spine-python-sidecar.md（M4.5 口径）
- **范围**: M4 十票（01 回测引擎、02 信号矩阵/编排、03 job/SSE/Backtest 页、04 派生指标列、05 因子 DSL/注册表、06 自定义因子 CRUD、07 因子检验/候选/mining 占位、08 热度因子、09 注册跟踪、10 策略观察扩展页）的全量契约偏差汇总与收口状态（**后端对齐** = 按契约实现；**[shim]** = 形状收口但语义有意收窄；**[勘误]** = 记录在案待后续里程碑；**[前端降级]** = 前端容错/交互退化声明）。port-trace（`docs/upstream/port-trace.yaml`）M4 移植面（票01 引擎/matrix 族、票02 SignalMaskBuilder/LimitLockFlags 族、票03 backtest.py、票05 dsl.py/registry.py、票07 factor.py/stats_v2.py、票08 FuyaoClient 热度三族）已在各票逐一登记核对；**票09（注册跟踪）为本仓新增语义无上游对应、票10 为前端扩展新文件（vendor 0 diff）——均不入 trace（各票已声明）；本票 11 无移植面、无新条目**。
- **验证**: `backend/start/src/test/`（BacktestApiFlowTest、FactorsApiFlowTest、FactorPlatformApiFlowTest、TrackPipelineFlowTest、TrackRepositoryPersistenceTest、TrackIncrementalConsistencyTest、TrackRegistrationExeTest 等）+ `scripts/dev/e2e-backtest-factors.mjs`（16 步全 PASS，独立复跑第二遍 16/16 交叉确认，见 `.scratch/m4-backtest-factors/issues/11-e2e-backtest-factors-evidence.log`，真实 TSP 数据 as_of=2026-09-04）。

## A. 回测引擎与策略回测异步面（票01/02/03，§2.8 = 后端对齐 + 工单授权偏离）

| # | 端点/面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| A1 | `POST /api/backtest/strategy/run` | **异步发起**（本仓实施偏差）：TSP 同步长阻塞契约 → `{ok, run_id, job_key, status:'running'|'done'|'error'[, result][, error]}`（工单授权；命中已完成任务直接回存 result）；`run_id`/`job_key` = 全参数摘要 md5 前 12 位（job 标识，TSP _make_job_key 同字段序） | 后端对齐（api-contract §2.8 已回写） | — |
| A2 | done 负载 `run_id` | **双 run_id 语义**（实施偏差，api-contract 已文档化）：发起侧 run_id = job 标识；done 负载内 run_id = 每次结果的 uuid 短码（10 位，TSP 同款）——两者不同源；断线重连比对面为「同参 done 同一 result run_id」 | 后端对齐（已声明） | — |
| A3 | `GET /api/backtest/strategy/stream` | SSE 语义 TSP strategy_stream 同构：同参（+user 维度）任务只启动一次、多连接订阅同一任务、断开不取消；progress{day,total,date,equity} 约每 20 交易日（引擎检查点）、重连从历史游标回放；连接前 4xx 预检（参数非法 400 / 配额或 SSE 连接数超限 429 `{detail}`）；**单用户并发 SSE 流上限 4**（§12.1 治理，本仓增量护栏） | 后端对齐（护栏为声明性增量） | — |
| A4 | `POST /api/backtest/strategy/cancel` | 体 `{qs}` 原样回传、后端按参数重算 job key 定位（TSP 同款）；运行中 cancel → `{ok:true}` + 任务终态 error「回测已取消」（**有终态不悬挂**，配额拒绝孤儿 job 终态化）；终态任务再 cancel / 未知任务 → `{ok:false, message:任务不存在或已完成}`；跨用户 qs（不同 user key）拒绝 | 后端对齐 | — |
| A5 | 除权日锁标志 | **close+raw_close 双序列移植**（票02 遗留硬约束 → 票03 交付）：TSP matrix.py L2185-2210 复权比跳变（>1e-6）参考价切前复权昨收口径——单序列移植会在真实数据除权日产虚假跌停锁 → 误挂 pending_exit | 后端对齐（port-trace 条目声明） | — |
| A6 | 预热段/缺省窗 | formal_range 参数位（信号全量评估后排除 warmup 段，TSP 同语义）；**start 缺省 = 最近 180 交易日窗**（TSP FACTOR_DEFAULT_DAYS 同值——裁量声明：TSP stream 的 start 缺省语义未逐字考证，取同值收口）；显式 start 按模拟域 [start, sim_end] | [勘误] 裁量声明 | — |
| A7 | `POST /api/backtest/run` | 基础回测 **matrix 引擎重实现替代 vectorbt**（spec 决议不引依赖）；entries/exits 策略 id 掩码直入同一引擎——与策略路径同编排同口径（flow test stats/逐笔等价对拍断言）；共用 per-user 日配额（超限 429） | 后端对齐（工单契约） | — |
| A8 | 配额面 | per-user 日配额 `quota.backtest.daily`（config_definitions 注册、缺省 10、配置链即时生效）；429 `{detail}`；触达经 `/api/backtest/status` quota 面板可见（不产生告警噪音）；**同参重连不占额**（订阅语义）；panel_cache 遥测五键为本仓扩展 | 后端对齐（本仓扩展已记） | — |
| A9 | 引擎退化态 | 无数据/无信号 → `stats.error='no data or no signals'` + 空 equity_curve/trades（TSP 同语义，200 正常终态）——E2E 演练选策略须挑窗口内有信号者（G 节注：consecutive_limit_ups 在流动性蓝筹上整窗零信号触发该退化态，改用 ma_golden_cross） | 后端对齐（TSP 同语义） | — |

## B. 因子平台：DSL/注册表/热度（票04/05/08，§2.8 = 后端对齐）

| # | 端点/面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| B1 | 77 内置注册表 | 目录顺序 = TSP 历史 FACTOR_COLUMNS 逐序对拍（_CATALOG 真跑 golden，不得重排）；58 值用例 + 28 错误用例对拍；**两个上游 bug**（winsorize 省参 IndexError、嵌套截面未捕获异常）登记 port-trace 并单测反向锁定 | 后端对齐 | 上游 checkpoint 跟进 |
| B2 | 覆盖档位（降级声明） | **64 全功能 + 15 降级**：turnover 系 6（缺历史时点流通股本数据面）+ 财务 PIT 7（缺 financials metrics 同步链路）+ 热度族 2（无 key/无累积历史）——注册表结构照移植、**值恒 null 不补零**、目录 `available=false` + `missing_dependencies` 非空标注（降级点亮，CONTEXT.md）；数据面到位即亮 | [勘误] 数据面归属后续里程碑 | 股本/财务数据票 |
| B3 | **热度因子 trial 面不接线（账面声明）** | `POST /api/factors/trial` 对热度族恒 400 E013 `missing[heat_rank]`（120 分区试算窗无热列装载器接入——**值恒 null 不冒充**）；run/batch 检验面经 HotnessColumnLoader 接入（票07 修复批次跨票缝收口）；key 配置 + 累积历史就绪后 trial 点亮另行评估 | [勘误] 如实声明 | trial 接线随需求票 |
| B4 | 热度数据面 | per-user key（user_secrets `fuyao` → env 兜底）按需拉取 + TTL 正负缓存（300s）+ per-key 单飞；无 key 零网络零日志；快照累积 V19 全局共享表（PK (snapshot_date, board, symbol) 幂等 upsert、保留 365d 惰性清理）；**不建全局周期管道**（SYSTEM key 池机制存在后再议，spec Q8）；heat_rank_change=(prev−cur)/prev 正=提升、仅股票（etf 目录过滤） | 后端对齐（§10.1 本仓新增口径无 TSP 对拍物） | SYSTEM key 池票 |
| B5 | `POST /api/factors/validate` 错误载荷 | 编译失败 → **200 载荷式** `{ok:false, errors:[{code,position,message}]}`（E001–E016 结构化错误码，TSP 同构）非 HTTP 400；空/超长公式（>2000）→ 400；他用户自定义因子引用编译可过但属主校验拒止 400「不支持的因子」（不泄露存在性） | 后端对齐 | — |
| B6 | `POST /api/factors/trial` | days ∈ [20,120] 缺省 40（TSP 同界）；小数 days 拒绝（pydantic int 同拒，不静默截断）；缺数据/缺列 → 400 E013 结构化错误（E2E 留证 ic_mean/-0.0714 真算面） | 后端对齐 | — |
| B7 | 自定义/复合因子（票06） | id 模式 `^uf_[a-z0-9_]{1,40}$` / `^cf_…`（store.py 逐字移植）；**注册表共享单例 + `u{userId}_` 前缀防撞**（目录按 user 收窄、跨用户不可见）；run/batch/trial/validate 四面属主校验（审查 Blocker 修复）；删除引用检查 409 `{detail:{message,references}}` + `?force=true` 越过；生命周期 draft→active→watch→retired 迁移矩阵 fail-closed；composite 成员 2~8、保插入序 | 后端对齐（本仓多用户方案，port-trace 裁量已记） | — |
| B8 | `asset_type` 域 | 目录/检验端点本仓只接受 `stock|etf`（TSP pydantic 口径另有 `index`，本仓不支持——api-contract 已记）；etf 过滤 = 70 项（财务 7 + 热度 2 仅股票）。✅ **检验端点 etf 路由已落地（2026-11-14 checkpoint §三十九）**：asset_type=etf → kline_etf_enriched 面板（此前校验在而路由缺的静默错数据收口）；trial/factor/run/factor/batch 全线程 | 后端对齐（已记）+ §三十九 翻面 | — |

## C. 因子检验 / 研究候选 / mining 占位（票07，§2.8 = 后端对齐）

| # | 端点/面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| C1 | metrics_v2 | Newey-West HAC t（nw_lag=1）/naive t/BH-FDR q/deflated Sharpe/PSR——scipy 无依赖手写（erf ~1e-14）；BH-FDR 最小 p 的 q ≤ 其余（flow test 断言） | 后端对齐（golden 逐值 1e-9） | — |
| C2 | **golden 重生成（实施偏差）** | 审查揪出生成器调用序失真：分组统计/多空被喂**舍入后净值**而 Java 同步偏离 TSP 未舍入生产口径（月频低波组 sharpe 可漂 ±0.07）——修复：Java GroupNavSeries 以未舍入 raw 驱动统计/多空、生成器还原 factor.py L611-616 原序、**golden 重生成并定量化登记**（group_stats 14/84 格、long_short 17 点/4 字段在新旧管线间不同） | 后端对齐（修复后重生成） | — |
| C3 | 装载护栏 | 全市场装载分区帽 420 + Semaphore 单飞（§12.7 内存红线 3GB→有界）；因子面板按需加载 9+1 基础列 + FACTOR_WARMUP_DAYS 预热（前 N 日不出值不补零）；预热不足/过滤后无有效数据 → 200 `{error}` 面（不冒充空统计）；未知因子 400 | 后端对齐（护栏为本仓增量） | — |
| C4 | `candidates` 基础 CRUD | promote/publish 升格动作归 M4.5（与挖掘运行时一体，spec 裁量）；写面 fail-closed（TSP _validate_* 同语义）：未知键/嵌套结构/非有限值（1e999→Infinity）/NaN → 400 不静默剔除；PATCH 双缺省 400；id 服务端 32 位 hex；user_id 隔离（跨用户 404） | 后端对齐 | M4.5 升格票 |
| C5 | mining 未启用态占位 | `GET runs` → `{items:[]}`；`GET config` → 默认形（schedule disabled、weekday=4 合法域 0..4）；`GET availability` → eligible=false 全键空形（TSP 前端类型键渲染不报错）；任务创建族（POST runs/auto、runs/{id} 族、promote/publish、PATCH/DELETE config）→ **501 {detail}**——与 optimize/walkforward 同式 | 后端对齐（占位契约，票03/07） | M4.5 sidecar 票（ADR-0007） |

## D. 注册跟踪（票09，本仓新增语义——TSP 无此物）

| # | 端点/面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| D1 | 契约风格 | workbench COLA Response（ADR-0006，`/api/track/*` 命名空间）——非 TSP 兼容原生 JSON（新语义无兼容约束）；不入 port-trace | 后端对齐（工单契约） | — |
| D2 | 增量记账口径 | 引擎为无状态闭区间模拟（无断点续跑面）→ **每次回调全区间重跑 [起始日, 当日] + 只落未记账点** + 引擎 `liquidateAtEnd=false`（默认 true 路径逐位不变，golden 佐证）；「逐日分段重跑累加曲线 ≡ 一次性全区间回测」逐点逐键严格相等（TrackIncrementalConsistencyTest）；唯一声明性偏差 = 区间末点差一笔报表强平费 | [勘误] 裁量声明（票09 已记） | — |
| D3 | 幂等/覆盖 | 幂等键 = (registration_id, trade_date) PK upsert **覆盖当日点**（数据修复重跑语义，非追加不重复二选一——取覆盖）+ signals 同事务 delete+insert 替换；保留窗口 `app.track.retention-days`（默认 365）回调每轮惰性清理 + `purgeAll()` 无条件出清；**内存面不适用声明**（链路零进程内状态） | 后端对齐（工单二选一裁量） | — |
| D4 | **无手动触发端点** | 记账 = `PipelineCompletionListener` 盘后回调（enriched 就绪即跑，非挂钟）；**HTTP 面无手动触发端点**（重跑 = 管道 rerun 同一幂等键）→ 离线参数（pipeline disabled）下 E2E 不可达——记账全链路（回调增量/幂等覆盖/隔离/停跑/异常隔离）由 TrackPipelineFlowTest 直种 onPipelineSucceeded 覆盖，E2E 以注册 CRUD + 观测三视图空态留证（G 节声明） | [勘误] 演练口径 | — |
| D5 | 停跑/隔离 | 扫描面只取 ACTIVE（pause/resume 即停跑）；注销 = DELETE 级联三表；user_id 全覆盖谓词、跨用户 id 一律 400 TRACK-006（不可见性）；单注册异常逐注册 try-catch + WARN 不拖垮整轮；per-user 注册上限 20（TRACK-009）；快照冗余 strategy_ref 列（执行期以列值传参，防 jsonb 脏写） | 后端对齐 | — |
| D6 | 名称/ST 面 | 本地无 instruments 名称表 → 名称空、ST 判定退化非 ST（与票03 同空表兜底，如实不冒充）；默认注册全市场面板（不传 symbols）大池长历史有算力成本——上限 20 兜底，建议带 symbols 白名单 | [勘误] | instruments 票 |

## E. 前端扩展页与未启用态机制（票10 + 票03/07）

| # | 面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| E1 | 扩展页 | `src/custom/stock-observe/` 四文件全在 custom 命名空间内（subtree 安全：vendor 核心文件 0 行 diff）；上游扩展五件套机制（自动发现/注册表/错误边界/导航并入）真实存在零改动；**ACTIVE 徽标 success 色板 token 不存在**（tailwind.config 无此色，样式整体失效）→ accent 替换（上游 MiningWorkbench 同款死类缺陷未复制） | 后端对齐/前端修复（票10 已记） | — |
| E2 | **未启用态机制修正（勘误回写）** | spec 原文「后端对应端点不实现（404 由前端探测）+ 前端 quiet 请求」→ 实际落地为「**后端空形占位**」：目录/查询类回空形/默认形（mining runs/config/availability）、任务创建类回 **501 {detail}**、cancel 回 `{ok:false}`——前端零改动、类型键渲染不报错、无全局 toast 噪音；spec Further Notes 修正注记已回写（票11） | [勘误] 已回写 | — |
| E3 | `benchmark_curve` | 策略回测结果键在、值为 **null**（基准对照曲线依赖指数日频数据面，未接线——不臆造空序列冒充）；前端对照层缺省不报错 | [勘误] 前端降级 | 指数数据面票 |
| E4 | `factor_attribution` | portfolio 模式因子归因键在（TSP 同名）；当前信号掩码面无因子值注入 → null（与 M4 因子检验面独立，不互相冒充） | [勘误] | 归因接线随需求票 |

## F. 打包/启动踩坑（非契约偏差，随本票发现记录）

- `-pl start spring-boot:run` 前必须先 `-pl start -am install -DskipTests` 刷新 `~/.m2` SNAPSHOT 构件（M2/M3 F 节同条目，本票复现核实）；`spring-boot:run` 不能与 `-am` 同用。
- 启动参数（本机现状，M3 deviations F 节同款）：WSL keeper（`sleep 14400`）+ `wsl docker start pgvector redis`（PG 55432 / redis 56379——iphlpsvc 幽灵占位迁移后的常备映射）+ `--spring.datasource.url=jdbc:postgresql://127.0.0.1:55432/stock?stringtype=unspecified --spring.data.redis.port=56379 --app.data.dir=D:/MyCode/PycharmProjects/tick-stock-panel/data`（真实 TSP 数据只读挂载，enriched 241 分区/5548 标的，as_of=2026-09-04）+ 离线三参数（`--app.pipeline.enabled=false --app.poll.trading-hours-gate=false --app.poll.trading-day-probe=false`）。Git Bash 下 `MSYS_NO_PATHCONV=1` 必须。
- E2E 配额预备：per-user 日配额缺省 10，两遍复跑 + 开发期重跑不够用——脚本以 `PUT /api/settings/user/quota.backtest.daily=50`（USER 覆盖，配置链即时生效）预备、收口步 DELETE 恢复默认（探针性设置用后即删）。
- 其余同 M3 F 节（本地 PG+redis 常驻即可起后端；本票 port-trace 无新条目——见头部范围声明）。

## G. E2E 演练口径

> **点亮页面映射**：Backtest 页主 tab（策略回测 run→SSE 进度→结果/净值/回撤/基准/交易明细/统计 + cancel + 断线重连，票03，步骤 3-6；基础回测 entries/exits，步骤 7；optimize/walkforward tab 未启用态，票03，步骤 15）· Factors 页 inspect/library/editor/composite（因子目录/降级标注，票05/08，步骤 8；validate/trial，票05，步骤 9-10；检验 run/batch + candidates 对话框存取，票07/06，步骤 11-13；自定义因子建档，票06，步骤 9/16）· 策略观察扩展页三视图（票10 ↔ /api/track/*，票09，步骤 14）· mining tab 未启用态（票07，步骤 15）；vendored 前端零修改（票10 仅 custom/ 新增），页面消费即端点契约。

- 脚本：`scripts/dev/e2e-backtest-factors.mjs`（API 契约级，范本 e2e-monitor.mjs：BACKEND_BASE/E2E_PASSWORD 环境变量、[PASS]/[FAIL] 逐行）。16 步：① 登录链（status→login→me=admin + 未登录 /api/factors 401）→ ② `/api/backtest/status`（quota/panel_cache 遥测形状）→ ③ `/strategy/run` 异步发起（ma_golden_cross × 3 标的 × start=2026-04-01，A9 注）→ ④ **strategy/stream SSE**（progress day 单调 + 全键；done 全形状 stats 六键/equity_curve/trades/per_symbol_stats；同参再发起 status=done 回存同一结果——job 复用 + 双 run_id 语义注）→ ⑤ 断线重连（同参二次 stream → progress 历史回放 + 同一 result run_id 终态）→ ⑥ cancel（逐次 nonce 参数保证新任务——注册表 TTL 300s 内上遍被取消任务的 error 终态不失效；{ok:true} + 重连同 qs 终态 error「回测已取消」）→ ⑦ `/run` 基础回测全形状 → ⑧ `/api/factors` 目录（stock=79 / etf=70 / 降级 15 全带 missing_dependencies / 热度族在册 / 非法 asset_type 400）→ ⑨ validate 两态（编译 OK 形状 + E001 载荷式错误 + 空公式 400）+ 探针自定义因子建档入目录 → ⑩ trial 真算 IC 快照 → ⑪ factor/run 单因子 IC 断言（ic_mean/ic_std/ir 有限值 + 分层/多空/换手/yearly_ic/ic_decay/run_id + 未知因子 400）→ ⑫ factor/batch metrics_v2 → ⑬ candidates CRUD（探针用后即删）→ ⑭ `/api/track/registrations` 注册 CRUD + 观测三视图空态 + pause/resume + 级联删 → ⑮ 未启用态探测（optimize/walkforward 501+cancel {ok:false}；mining runs 空形/config 默认/availability eligible=false/runs+auto 501；无 5xx）→ ⑯ 探针清理 sweep（自定义因子 force 删 + candidates/注册残留复查 + 配额覆盖恢复——库态零探针污染）。
- **记账链路离线声明（步骤 14）**：注册跟踪记账 = PipelineCompletionListener 盘后回调，HTTP 面无手动触发端点（D4）；离线参数下管道停用不可达——E2E 以注册 CRUD + 观测空态留证，记账全链路由 TrackPipelineFlowTest（直种 onPipelineSucceeded）覆盖。
- **浏览器人工点验未执行声明**：本票点亮留证为 **API 契约级**（M2/M3 同口径）——Backtest 页 SSE 进度条/结果渲染、Factors 页四 tab 交互、策略观察扩展页三视图渲染、mining/optimizer/walkforward tab「未启用」降级显示均未做浏览器人工点验；前端消费形状以 vendored api.ts 逐键对齐（各票 S1 FlowTest）与 E2E 断言为据，**页面截图由主上下文补采**（见 H 节）。
- 留证：`.scratch/m4-backtest-factors/issues/11-e2e-backtest-factors-evidence.log`（16/16 PASS ×2 遍独立复跑交叉确认；日志不含密钥明文）。

## H. 验收声明、勘误回写核对与浏览器证据占位（票11 本票收口）

- **INTEGRATION-PLAN §六 M4 行验收「Backtest/Factors 页点亮；口径对拍」达成**：引擎/因子 IC/分层/metrics_v2 与 TSP golden 逐值对拍全绿（票01/02/04/05/07，1e-9）；两页主 tab 端点族 E2E 全 PASS（G 节映射）；策略观察扩展页挂载 + 三视图（票10，数据面 E2E 步骤 14）；挖掘/优化 tab 干净降级（步骤 15 占位契约）。**M4.5 拆分注记落盘**：§六 M4 行后补拆分行（挖掘面按 ADR-0007 改受管 Python sidecar 直跑 TSP 原码——放弃移植、上游自动跟随；optimizer/walk-forward 随之顺延；本里程碑交付其未启用态）+ 版本表 v2.10（2026-09-09，M4 完成 + M4.5 拆分）。
- **spec 勘误回写**：未启用态机制修正注记（E2 节）已回写 spec Further Notes；api-contract.md §2.8 已在票03 回写（异步契约 + 双 run_id + asset_type 域 + total 语义），票07 回写 mining availability 合同形状（eligible 键）——本票核对无新增形状漂移，**无需进一步勘误回写**。
- **浏览器补采（已完成，2026-09-09 主上下文 browser-use；vite dev 3012 代理 8080，admin 会话）**：
  - ① **Backtest 页主 tab 全链点亮**：26 builtin 策略芯片选择（布林突破 × 全市场）→ 运行 → SSE 进度 → 结果面板（64 天 / 总耗时 4.1s；12 统计卡：总收益 -16.48%、年化 -50.80%、夏普 -2.23、最大回撤 -24.71%、蒙卡回撤中位/95% -82.96%/-92.56%、胜率 6.25%、盈亏比 0.32、交易数 16、最终权益 835150.34；成交约束条「满仓未买 6912 次 · 涨停未买 37 次」——T+1 口径真实数据生效；净值/回撤/仓位三线图；每日交易(6)/交易明细(16)/选股分析(16) 三 tab）；**配额 429 错误条 UI 呈现**（「回测日配额已用尽（11/10）…quota.backtest.daily」，提额后重跑成功）。
  - ② **Factors 页检验 tab 点亮**：「已选 79/79」（77 内置 + 2 热度族）、六套预设组合、动量/均线偏离/超买超卖/趋势分组勾选面、资产范围 股票/ETF、自动挖掘入口；挖掘 tab 为 M4.5 未启用面。
  - ③ **策略观察扩展页三视图点亮**（/track/observe 直达）：注册列表（ACTIVE 徽标 accent 着色=票10 审查修复生效、起始日/标的/操作列）+ 净值视图（空态语义「注册后首个交易日盘后管道回调时生成」）+ 持仓视图 + 信号流水视图，全接真实 /api/track/*；探针注册用后即删（registrations=[] 复核）。
  - ④ **已知噪音/偏差（报告后即修）**：截图时右下角曾周期性弹「No static resource api/pipeline/jobs」toast——TSP 前端 Layout 数据同步指示器轮询面，后端原无该端点；**已按未启用态空形占位惯例修复**（GET /api/pipeline/jobs → {active_id:null, jobs:[]} 空形 + /run、/jobs/{id}、/jobs/{id}/cancel 501 {detail}；PipelineTspController + PipelineJobsPlaceholderFlowTest），Layout 轮询零报错。侧边栏「策略观察」导航项未出现（路由直达可用，导航合并排查归 M4.5 前小修）；mining/optimizer/walk-forward 未启用态 tab 未单独截图（API 级 E2E 步骤 15 已锁 501/空形无 5xx）。
- **port-trace**：本票无移植面、无新条目（头部范围声明）；M4 全部移植面条目已在票01/02/03/05/07/08 各自登记。

## I. TSP checkpoint 更新（M4.5 前置，2026-09-09）

`git subtree pull --prefix=external/tick-stock-panel tsp main --squash`：e9359c4fa → 9a4bdcd07（120 文件 +8301/-1603，零冲突，custom/stock-observe 完好）；前端 tsc+vite 契约探测通过。

**port-trace 漂移三分档（baselines 保持 e9359c4fa 不动，漂移即待办信号）**：
- **P0：无**——api/backtest.py、api/mining.py、api/factors.py 零漂移（契约层稳定，我们的 TSP 兼容端点仍对齐）；engine.py 撮合/T+1/统计语义零变化。
- **P1（M4.5 输入）**：factors/ext_factors.py +347 新增（上游外部因子族，与我们热度因子对表）、registry.py +19（注册 ext_factors）、engine.py data_generation_await（enriched 发布等待，worker 稳健性——sidecar 直接受益）。
- **P2**：pipeline.py +11、前端体验面（StrategyBacktest 叠加创建/Screener/Review）；api.ts 为纯客户端加固（30s 超时/计算面 300s），零端点变化。

**小尾巴1（侧边栏导航项）结案**：非缺陷——vite 重启后模块图瞬态；当前实测「策略观察」导航项正常出现于侧边栏末尾（order 500），路由+导航+页面三面均可用。
