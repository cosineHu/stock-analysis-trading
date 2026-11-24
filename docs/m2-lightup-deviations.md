# M2 点亮偏差记录（票09：Screener 页）

- **日期**: 2026-09-07
- **关联**: 票 09（M2 验收：Screener 页点亮收口）、docs/api-contract.md §2.5/§2.6、ADR-0006（双前端双契约）、`docs/m1-lightup-deviations.md`（范本与 M1 先例）
- **范围**: 以 vendored TSP 前端（`D:\MyCode\PycharmProjects\tick-stock-panel\frontend`，React+vite）Screener 页为对象、本后端为唯一后端点亮时，发现的每一处前后端契约偏差及其收口（**后端对齐** = 本票新实现；**[shim]** = 契约形状收口但语义有意收窄；**[勘误]** = 记录待后续里程碑，不改契约文档正文；**[前端降级]** = 前端对缺失端点有容错或交互路径退化，记录声明）。零 vendored 源码修改。
- **验证**: `backend/start/src/test/java/com/cosine/stock/StrategyCatalogApiFlowTest.java`（7 用例）+ `scripts/dev/e2e-screener.mjs`（13 步留证 = 12 断言 + 1 INFO，全 PASS，见 `.scratch/m2-indicators-screener/issues/09-e2e-screener-evidence.log`，真实 TSP 数据 241 分区 / 5548 标的）。

## A. 策略目录（§2.6，本票新实现 = 后端对齐）

Screener 页策略卡真实消费源是 §2.6 的 `GET /api/strategies`（前端 `api.screenerStrategies` 读 `data.strategies` 映射为 presets），并非票07 的 `GET /api/screener/strategies`（`{presets}`）——两形状本票起并存同源。

| # | 端点 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| A1 | `GET /api/strategies` | 后端原缺（票07 仅 `/api/screener/strategies`）。新增：`{strategies: StrategyDetail[], load_errors}`；条目 = 票07 目录条目 + §2.6 其余键契约默认值（scoring_directions/entry_signals/exit_signals/风控/持仓/composite_children 恒空或 null——Java 侧 META 未接线，不臆造） | 后端对齐（`adapter.web.tsp.StrategyTspController`） | ✅ 已收口：META 展示面（tags/scoring/entry_exit 信号/风控/持仓）checkpoint §二十八；scoring 运行面（截面评分驱动行序）checkpoint §二十九 |
| A2 | 工单 AC「26 个可见」 | 实际可见 **25 条**：26 注册 builtin − research_only（factor_rank_research，截面研究策略无默认参数不可直接运行）。TSP 同语义（research_only 不入目录） | [勘误] 按 TSP 实际语义收口，AC 数值勘误 | — |
| A3 | `GET /api/strategies?asset_type/timeframe` | 过滤语义 = 条目声明列表不含该值 → 剔除（etf/1m/index → 空目录而非报错），TSP 同语义。✅ **etf 目录已翻面有内容（2026-11-14，checkpoint §三十五）**：`?asset_type=etf` → 13 只 META 声明 etf-capable 的策略（上游 seeds `["stock","etf"]` 逐 id 对拍）；组合条目 stock-only 不入；`?asset_type=index` → 空目录 | 后端对齐（内存过滤；目录条目 asset_types 由 StrategyMetaCatalog 提供） | screener 求值面已同步翻面（run/run_preset/run_all 路由 kline_etf_enriched，SCREENER-007 收窄为 stock\|etf 唯一门——见 §2.5 注）；1m 属 minute_filter 通道未接线 |
| A4 | `GET /api/strategies/{id}`（含 `/source` 与 config 写族） | 未知/空 id → **400 代 404**（票07 已定偏差沿用，COLA BizException 统一映射）。research_only id → **400（目录外无详情/配置面）**：不入目录的策略同样不可经详情/source/config 寻址（TSP 语义 research_only 无运行面） | 后端对齐（`findCatalog` fail-closed） | — |
| A5 | `POST/PATCH /api/strategies/config`、`DELETE /api/strategies/config/{id}` | ✅ **已真做（2026-11-14，checkpoint §二十七，撤 shim）**：`StrategyConfigExe`（上游 strategy/config.py 直移适配）——per-user 档（`user_data/strategy_overrides/{userId}/{id}.json`，本仓多用户惯例；上游单用户桌面形态无 user 维度）save 全量覆盖写 / patch 读-改-写 / delete 幂等 / load fail-open / normalize（basic_filter 清 null 键）。消费接线：detail 与目录投影 merge（name/description/basic_filter/params default 并覆盖值——Settings 对话框回读生效）；运行链 params merge（run_preset 单跑/批量/组合同一路径，`StrategyParams.of` schema 校验——未知参数/越界值 fail-closed 400）。诚实边界（2026-11-14 §二十九 复核更新；<b>2026-11-24 M138 再更新</b>）：scoring/scoring_directions 覆盖键<b>已消费</b>（checkpoint §二十九：META 种子评分 + 覆盖合并/scoring_replace 整体替换、方向过滤，驱动运行行序）；<b>overlay_filter 覆盖键已消费（M138）</b>——保存门（POST/PATCH 校验，非法条件 400 STRATEGY-005，上游 validate_overlay_conditions 移植）+ 运行链 Stage 2.5 入场硬过滤（`EntryOverlay`：选股 run_preset/run_all/组合子策略 + 监控策略规则四处接线，AND 进 entry、exit 原样、未配置零行为变化、数据缺值 fail-closed false、监控签名折叠防陈旧告警——上游 engine.py:1127 对偶；运行快照 params 并 overlay_filter 键自述）；entry_signals/exit_signals/风控/children 覆盖键仍<b>原样落盘不消费</b>（运行链无这些求值面；如实不接，不臆造生效） | [勘误] 已收口（params/name/display/scoring 族）| 信号/风控族随对应求值面票 |
| A6 | `GET /api/strategies/{id}/source` | M2 策略为编译期内置 Java 类，无 Python 源文件 → code 为合成说明文本、`source:"builtin"`。前端降级行为：「AI 修改」入口可读取后跳转 builder，但 builder 的 build/save 族（D1）未实现 | [shim] + [前端降级] | 随 AI 建策略族排期 |
| A7 | `POST /api/strategies/reload` | 策略目录无文件系统来源（编译期内置）→ reload 为 no-op 计数 `{ok:true,count:26}`；前端「重载」按钮的 runAll 重跑语义由 run_all 承接 | [shim] | — |
| A8 | `DELETE /api/strategies/{id}` | 内置策略不可删除 → fail-closed 400（TSP 同语义）。✅ **组合删除面已真做（2026-11-14，checkpoint §二十四）**：composite id 经组合库原子删除（存在依赖引用 → 409 STRATEGY-409 上游 find_dependents 同语义；幂等） | [勘误] 已收口（组合面） | — |
| A9 | AI 建策略族与 custom-signals 族 | **后续里程碑收口（2026-11-14 复核更新）**：ai/test + custom-signals/ai/generate + strategies/build 与 /build/stream 已真做（M3+ STRATEGY-501 信号级，checkpoint §十八）；ai/iterate 已真做（checkpoint §二十三）；composite/save 真做（COMBO-501 §十二）；code/validate、code/save、ai/save 保持 C 档永久拒（Python 执行面部署形态差异，STRATEGY-BUILD-001） | [勘误] 大部分已收口 | 剩余为 C 档永久拒 |
| A10 | `POST /api/strategies/run`、`/run-all`（§2.6 形状） | **已补齐（复核更新）**：两路由均已实现（run=按 id 执行同 ScreenerRunExe 薄投影、run-all=摘要投影 `{as_of, results:{id:{total,as_of}}}`）；参数覆盖经 §二十七 per-user 档 merge 生效 | [勘误] 已收口 | — |

## B. 数据面状态（§2.11 标 [M6+]，点亮必需提前）

| # | 端点 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| B1 | `GET /api/data/status` | 契约标 [M6+]，但 Screener 页 as_of 唯一来源即 `enriched.latest_date`（缺它日期器不初始化、自动运行链不触发）→ **最小实现提前**：enriched TableStats 真实聚合（rows=Parquet footer 全表行数、earliest/latest=分区边界、symbols_covered=最新分区 footer 行数（依赖写入侧分区 symbol 唯一不变量；损坏分区 → null 前端容错）、trading_days=分区数）；storage 中 enriched_files/enriched_size_mb/**total_size_mb**（Data 页非可选消费键，M2 仅 enriched 一张表 = enriched_size_mb）为真实值、其余 0。etf_daily/etf_enriched/etf_instruments 三表位真值（2026-11-14 checkpoint §四十：数据链已通——footer 口径同形聚合，无数据 null 降级）；**剩余槽位真值收口（2026-11-15 checkpoint §四十二）**：daily（kline_daily footer 口径——vendor Data 页 `hasData` 门只认 instruments/daily 两键，本槽位非 null 即解锁整页首装空态）、index_daily（kline_index_daily 同构）、index_instruments（rows/symbols_covered/named，latest_as_of 恒 null——本仓目录无 as_of 列）、adj_factor（单文件全读，日期边界对齐 kline_daily 覆盖区间——上游 `_safe_aggregate_adj_factor` 语义）、minute（分区目录轻量口径 rows/symbols_covered 恒 0——上游 `_safe_aggregate_minute` 同形）、financials（五表 rows/symbols，`FinancialTableStore.readTable`）；storage 块 daily/minute/adj_factor 真实聚合（total_size_mb=各面合计）；**instruments（个股目录）与 index_enriched 恒 null**——本仓无个股 instruments parquet 写入方（标的目录从 kline 分区推导）、指数无复权/停牌面（raw 即口径无 enriched 分表），诚实缺位；`checked_at`/`next_pipeline_run` 等调度键缺省（Data 页消费键不实现）。**全端点 footer 元数据口径（O(分区数) 次 footer IO，不读数据页）；损坏分区跳过计入 corrupted 不裸 500**（票07 损坏快照同语义；注意 `readPartitionAll` 仍为全解码路径，损坏分区在其上会抛——状态面板不经过它） | 后端对齐（最小子集，`app.data.executor.DataStatusQryExe` + `adapter.web.tsp.DataTspController`） | [M6+] 按契约补齐全形 |

## C. Screener 行形状（§2.5，票07 已定语义的显示面偏差）

| # | 端点 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| C1 | ScreenerResult.rows | 行 = symbol/date/name(null) + ScreenerFields 全列（bar 指标 + 估值列）。前端列模型消费的部分键不在行内：`change_amount`/`amplitude`/`float_shares`（流通值列）/`annual_vol_20d`/`high_60d`/`low_60d`/`momentum_5d..60d`/`deviate_*`/`signals` → 前端渲染「—」（优雅降级）；`name=null` → 名称列/个股预览标题空（M2 无名称表，M1 C5 同源） | [勘误] 前端降级声明 | 名称/派生列随 instruments 数据面与指标落盘排期 |
| C2 | `POST /api/screener/run` | 票07 已定语义沿用：空条件 0 行、不套 basic_filter、未知策略（run_preset）400 代 404、timeframe 仅 1d、无数据 as_of=null。asset_type：✅ **etf 已翻面可运行（2026-11-14 checkpoint §三十五）**——SCREENER-007 收窄为 stock\|etf 唯一门（index 400），etf 求值路由 kline_etf_enriched 分表 | [勘误] 票07 已记录 + §三十五 翻面 | — |
| C3 | `GET /api/screener/limit-ladder` | 现行连板口径：tiers/counts（up/down），无炸板/断板信号列（`status`/`sealed_*` 属 §2.5 [M3]）；Screener 页不消费该端点（LimitUpLadder 页消费），契约形状已在票07 S1 断言 | [勘误] 票07 已记录 | M3 |
| C4 | `GET /api/overview/market`（§2.5 标 [M2] 大对象） | **Screener 页不消费**（仅 Dashboard/Review 引用）→ 本票不实现（点亮无需，避免臆造 16 组聚合）。E2E 第 12 步留证 404 | [勘误] 未实现 | Dashboard/Review 点亮票按消费面最小实现 |

## D. 启动 shim 沿用（M1 B 节，本票核对无新偏差）

`GET /api/settings`、`/api/settings/preferences`（含 `screener_auto_run=false`）、`/api/capabilities`（空能力表 → 分时列禁用，前端优雅降级不请求分钟批量）、`/api/settings/minute-refresh/status`（healthy=false）、`/api/data/version`、`/health` 均沿用 M1 shim。

| # | 偏差 | 收口 | 后续 |
|---|---|---|---|
| D1 | `screener_auto_run` shim 默认 **false** ≠ TSP 默认 true → 页面进入不自动批量跑（用户在系统设置开启后生效；且前端策略卡列表来自 localStorage 策略池，首访为空池时本就不触发） | [勘误] 维持 M1 B2 shim | 设置持久化票对齐默认值 |
| D2 | `PUT /api/settings/preferences/screener-result-columns`（结果列配置持久化）未实现 → 前端 catch 回退 localStorage（代码内置容错），列配置仅本地生效 | [前端降级]（M1 E 节写入型偏好未实现的延续） | M2+ 设置持久化 |
| D3 | watchlist 族（`GET/POST/DELETE /api/watchlist`、`/batch`，§2.4 标 [M1]） | **已收口（复核更新）**：WatchlistTspController 全家族在位（enriched 视图 + CRUD）；本行记录的「恒空/toast」降级行为不再成立 | [勘误] 已收口 | — |

## E. 本票新增/触碰面汇总

- 后端新增：`adapter/web/tsp/StrategyTspController.java`（A1/A3–A8）、`adapter/web/tsp/DataTspController.java`（B1）、`app/data/executor/DataStatusQryExe.java`（B1）、`ParquetEnrichedRepository.storageStats()` + `latestPartitionRowCount()`（B1 聚合；corrupted > 0 时 WARN 留痕）。
- 后端触碰：`ScreenerTspController.presetEntry` 包内可见化（供 StrategyDetail 复用，票07 输出形状零变化，`ScreenerApiFlowTest` 回归守护）。
- S1：`start/src/test/.../StrategyCatalogApiFlowTest.java`（7 用例：目录形状/过滤、详情/400、source/reload/config shim、data/status 统计与冷启动降级、目录→run_preset 贯通链）。
- E2E：`scripts/dev/e2e-screener.mjs`（13 步 = 12 断言 + 1 INFO，BACKEND_BASE/FRONTEND_BASE/E2E_PASSWORD 环境变量，[PASS]/[FAIL] 逐行）。
- vendored 前端：**零修改**（`npx tsc --noEmit` 零错误）。

## F. 打包/启动踩坑（非契约偏差，随本票发现记录）

- `-pl start spring-boot:run` 以 `~/.m2` 上的 SNAPSHOT 构件解析兄弟模块——源码更新后须先 `./mvnw -pl start -am install -DskipTests` 刷新，否则跑旧码；并发 Maven 进程下可能读到半写入构件（`Unexpected end of ZLIB input stream` 启动即炸），重跑 install 即恢复。`spring-boot:run` 不能与 `-am` 同用（run goal 会落到无 mainClass 的 parent 上）。
- 本机常驻 127.0.0.1:5432 PG（库 stock）+ 6379 redis 即可起后端（Flyway 自动迁移）；真实 TSP 数据目录以 `--app.data.dir=D:/MyCode/PycharmProjects/tick-stock-panel/data` 只读挂载（enriched 241 分区/5548 标的）。

## G. E2E 演练口径

- vite 代理目标由环境变量决定：`BACKEND_PORT=8080 npx vite --port 5173`（vite.config.ts 默认 3018，不设会代理到 TSP Python 栈端口）；本机 3018/5173 若被占用则换口（`--port 5174` 等），E2E 以 `FRONTEND_BASE` 注入。
- 离线演练参数：`--app.pipeline.enabled=false --app.poll.trading-hours-gate=false --app.poll.trading-day-probe=false`（Screener 全链只读本地 enriched，无需 TickFlow/管道）；生产**不得**关闭交易时段门控（同 m1-lightup-deviations G 节）。
- 留证：`.scratch/m2-indicators-screener/issues/09-e2e-screener-evidence.log`（12/12 PASS；同脚本独立复跑第二遍亦 12/12，交叉确认）。

