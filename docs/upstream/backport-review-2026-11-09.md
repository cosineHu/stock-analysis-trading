# 上游回移植复查报告 2026-11-09（TSP 79 条漂移审计）

> **执行摘要**：本次审计运行标识 `dwfrun-2467e356-0151-4103-8eb3-e89af662e793` 对 TSP（tick-stock-panel）
> subtree pull `cf137e01d→b8303417f`（1299 commits，v0.3.25→v0.3.34+）产出 **79 条 DriftFinding**。
> 汇总编辑以独立复核人身份对全部 **24 条 drift=needs_backport** 逐条重跑 git diff 核对证据：
> **24/24 verified，0 条 unconfirmed，0 条改判**。none/compatible 未逐条复核（不在工单范围）。
> 两处明细措辞校正（不改分类）：见「复核校正」节。

## 统计

| 分类 | 条数 | 占比 |
|---|---|---|
| none（上游零漂移） | 25 | 31.6% |
| compatible（有漂移但 Java 消费面未触及/方向一致） | 30 | 38.0% |
| **needs_backport（实质口径漂移，需回移）** | **24** | **30.4%** |
| 合计 | **79** | 100% |

## 复核方法与基线说明

- **基线 54ef03ac7**（TSP 应用面 findings）：上游仓提交，**非本仓祖先**（`git merge-base --is-ancestor` exit 1，subtree 为 squash 合入），树根为上游仓库根。复核命令统一为 blob 对 blob：`git diff "54ef03ac7:<上游路径>" "HEAD:external/tick-stock-panel/<上游路径>"`——直接对 `external/...<path>` 跑 `-- <path>` 会因前缀不匹配误报全量新增。
- **基线 9e91bd6c97d3**（回测域 findings）：**本仓历史提交**（`docs: 建立 CONTEXT.md…M4`，含旧 subtree 树，是 HEAD 祖先），复核命令为路径式：`git diff 9e91bd6c97d3 HEAD -- external/tick-stock-panel/backend/app/...`。与原 evidence 记载一致。
- **Java 侧负向核查**：对 24 条逐一 grep/读 Java 镜像文件与 `scripts/sidecar/mining_worker.py`，确认本仓确保持旧口径（file:line 见明细表）。
- 新头锚点：`git cat-file -t` 确认 54ef03ac7 / b8303417f / 9e91bd6c97d3 / cf137e01d 均在库；HEAD 工作树 clean（本次复核只读代码，未改外部文件）。

## needs_backport 明细表（24 条，复核状态全部 verified）

> 「上游变更（复核命中）」列摘录本次重跑 diff 实际命中的关键行；「Java 侧」列为本仓旧口径锚点。

| # | java_class | 上游变更（复核命中） | 对本仓影响 | 建议 | 复核状态 |
|---|---|---|---|---|---|
| 1 | `domain.market.PriceLimits` | `+_GEM_PREFIXES=("300","301","302")`、`+GEM_20PCT_LIMIT_START_DATE=date(2020,8,24)`、`+if _is_gem(symbol) and trade_date < GEM_20PCT…: base=MAIN_BOARD_LIMIT`、`+no_limit_window_days/is_no_limit_day`（price_limits.py，54ef03ac7 blob diff +143/-5） | PriceLimits.java:34-35 仅 300/301/688/689，无 302 前缀、无创业板回溯、无注册制无涨跌幅窗口——历史日期涨停判定与上游分歧 | 回移 302 前缀 + GEM 回溯 + 无涨跌幅窗口族；下游 LimitStreakCalculator/LimitLockFlags 经 priceLimitPct 消费，一并回归 | verified |
| 2 | `domain.indicator.TrendBasicIndicatorCalculator` | `+from app.market_time import cn_today, trading_minutes_elapsed`、`+pl.when(pl.col("date")==cn_today()).then(volume*(240.0/elapsed)/_vol_ma5_prev)`（pipeline.py blob diff，vol_ratio_5d 盘中折算分支） | Java:21 契约公式为纯 `volume/mean(volume.shift(1).rolling_mean(5))`，无盘中上下文入参；volRatio5d 为显式契约字段（TrendBasicIndicators.java:22） | 先确认 Java enrich 是否消费盘中部分量行；契约层 javadoc 标注上游分支或补 elapsed 入参 | verified |
| 3 | `domain.indicator.LimitStreakCalculator` | `+.then(close.shift(1).over("symbol") / _adj_today)  # 除权: 除权参考价`、`+no_price_limit = …(limit_up>=哨兵) | window_no_limit`、`+pl.when(_no_price_limit|…).then(None)`（pipeline.py blob diff） | Java:75-77 `prevRef = prevRawClose * prevFactor` 正是上游修掉的旧式（除权日误判封板）；streak 恒非 null | 回移除权参考价公式（prevRawClose×F(prev)/F(today)）与无限制日 null 语义；Golden 测试同步更新 | verified |
| 4 | `domain.indicator.EnrichedRow` | `-signal_*`（19 布尔列）、`+limit_up_price/limit_down_price`、`+_PUBLICATION_CLAIM_WAIT_S`；连板 `.then(None)`（pipeline.py blob diff） | ENRICHED_STORAGE_COLS 15 列未变，但 consecutive_limit_ups/downs 语义变更（无限制日 null）——EnrichedRow.java:32-33 primitive long 不可空 | 随 LimitStreakCalculator 回移一并决定 Java 表达（Long 置 null 或 0+注明口径） | verified |
| 5 | `domain.strategy.builtin.FactorRankResearchStrategy` | 策略文件仅 1 行 description 文案（`受控多因子截面评分、阈值与排名选股策略→…排名策略`）；同列 matrix.py（9e91bd6c97d3 路径 diff +173/-43）：`reference = np.where(adjustment_changed, previous_close / safe_adjustment, previous_raw)`、`pre_gem_pct = numpy_gem_pre_registration_vector(...)`、`startswith(("300","301","302"))`、`stripped=(window*values-close)/(window-1)` | LimitLockFlags.java:121 `reference = adjustmentChanged ? prevClose : prevRaw`（无÷adjustment）、PriceLimits.java:34 缺 302 均落后于上游口径 | 回移 matrix.py 三处涨跌停口径至 LimitLockFlags+PriceLimits；独立复核 BacktestEngine 是否有 matrix.py:2391 同源参考价回退路径；评分逻辑本身无需动 | verified |
| 6 | `app.watchlist.WatchlistEnrichedQryExe` | `+"dates": {"stock":…,"etf":…,"index":…}`、`+@router.post("/prepare")`、`+row["quote_freshness"]`、`+pct_since_added`/`+limit_up_price`/`+prepared_daily`、`_parse_ext_columns` 改三元组 `(config_id, field_name, at)` + `collapse_ext_rows_at` 替换 `.unique(keep="last")`（api/watchlist.py blob diff +236/-30） | WatchlistEnrichedQryExe.java:57 仅 `{rows, as_of, elapsed_ms}`；Controller 无 /prepare | 至少补 dates 与行级 pct_since_added/added_at；ext_columns @时间点语义与 /prepare 记候选清单 | verified |
| 7 | `app.monitor.MonitorRuleExe` | `+if only in ("index","etf"): rule["asset_type"]=only`、`+skipped` 字段 + `_strategy_available(engine,…)`/`engine.has(strategy_id)`（#490 死规则防护）、`+paper_watch.sync_from_state(...)`（api/monitor_rules.py blob diff +67/-20） | MonitorRules.java:519-525 仅 index 限 signal/price 镜像，无 ETF 纠偏、无 skipped | 回移 ETF reconcile 口径与 /seed skipped 字段；paper_watch 重注入确认本仓是否消费后再定 | verified |
| 8 | `app.monitor.MonitorOptionsExe` | `for k,v in ENRICHED_COLUMNS.items() if k.startswith("signal_")` 分支删除；`"key": f"csg_{cs['id']}"` → `intraday_column_name(cs["id"]) if timeframe=="intraday" else resolve_column(cs)`（api/monitor_rules.py blob diff） | MonitorOptionsExe.java:55-56 builtin/custom signals 均空集（键保留）——当前输出不受影响，属**潜在契约面** | 记入 M5/M6 前置：接线自定义信号时对齐 resolve_column/intraday_column_name 键名口径 | verified |
| 9 | `app.monitor.MonitorEngineExe` | `-"pool_entry": "进入选股结果"` → `+"进入策略结果"`（含 new_entry）、`+hit_text = "命中 " + "、".join(self._signal_label(s) for s in signals)`、`+_signal_label`（csg_/csgi_/signal_ resolver）（strategy/monitor.py blob diff） | MonitorEngineExe.java:668/:897… `signals` 恒空数组、:865 `进入选股结果`、:677 defaultThresholdMessage 为旧全量条件摘要格式 | 回移命中信号前置格式 + action 文案改「策略结果」，评估 events.signals 填真实命中集合 | verified |
| 10 | `app.monitor.AbnormalViewExe` | `+def _is_closed_session(): return trading_day.is_trading_day() is False`、`+if not includes_today and (today.weekday()>=5 or _is_closed_session()): includes_today=True`（abnormal_moves.py blob diff） | AbnormalViewExe.java:108 includesToday 无周末/休市闸——非交易日会把 stale 当日涨跌重复叠进偏离窗口 | 回移周末 + trading-day 休市闸（无探针时先补 weekday>=5 短路并标注差异） | verified |
| 11 | `domain.backtest.BacktestEngine` | `+if config.entry_fill=="close_t" and bool(matrix.limit_up_locked[time_id,asset_id]): return False,"buy_limit_up"`（HEAD engine.py L1110/L2121 两处买入路径）、`+_try_close(..., force=True)` 期末强制落账、`+_std=float(np.std(pnls, ddof=1))`（三处）、max_high 改 `entry_price if close_t and not _intraday_entry(...)`（9e91bd6c97d3 路径 diff +510/-77） | BacktestEngine.java:31 注释仍「一字涨停禁买」、:180 `if(!closed && pos.pendingExitReason==null)` 期末跳过递延仓、:135 入场日 high 计入 maxHigh、NumericCompat.java:55 std 为 ddof=0 | 回移 close_t 封板闸、期末强制落账、sharpe ddof=1、max_high 时间口径四项（均改变回测数值） | verified |
| 12 | `domain.backtest.MarketMatrixBuilder` | `+stripped = (float(window)*values - market.close)/float(window-1)`、`+resolved_reference_price[use]=stripped[use]`、`-_DIRECT_MATRIX_LOADER_VERSION=4`→`+5`（matrix.py 9e91bd6c97d3 路径 diff） | MarketMatrixBuilder.java:115 直接注入 maN 原值（无剔除当根收盘） | 回移 maN 剔除当根收盘口径；有矩阵磁盘缓存则同步升缓存版本 | verified |
| 13 | `domain.backtest.LimitLockFlags` | `+safe_adjustment = np.where(...)`、`+reference = np.where(adjustment_changed, previous_close/safe_adjustment, previous_raw)`、`+pre_gem_pct = numpy_gem_pre_registration_vector(...)`、`+numpy_limit_pct_for_date(...)`（matrix.py 9e91bd6c97d3 路径 diff）；price_limits.py 同 #1 | LimitLockFlags.java:121 直接用前复权昨收（正是上游修的 bug）；PriceLimits 无 GEM/无窗口规则 | 回移除权参考价修复（直接改变锁标志输出）与 GEM/无涨跌幅窗口规则；升矩阵缓存版本 | verified |
| 14 | `app.backtest.BacktestJobRegistry` | `+def _stamp_daily_data(...)`/`+def _daily_data_revisions()`、`+j.daily_data_revisions != revisions → result=None` 换代失效、`+_MAX_ACTIVE_JOBS=32`/`+_MAX_FINISHED_JOBS=16`、`+_acquire_or_evict_job(..., force=...)`、job key 尾加 `|{position_policy}|{position_policy_params}|force={force}`（api/backtest.py 9e91bd6c97d3 路径 diff +390/-145） | BacktestJobRegistry.java:47-48 仅 TTL=300s 懒清理；grep daily_data_revisions 全仓 0 命中；BacktestRequests canonical key 无新字段 | 回移 daily_data_revisions 响应戳与换代失效、force 重跑语义；position_policy 按需排期并显式登记白名单差异 | verified |
| 15 | `app.backtest.BacktestMarketView` | `-attempts = 1 if expected_generation is not None else 2` → `+attempts = 2`（两处）、`+def _range_cache_generation(self, asset_type, end, expected)`（缓存身份= `snapshot.through(end)`）、`+from app.services.daily_health import assert_usable`、`+def data_generation_await(...)`（engine.py 9e91bd6c97d3 路径 diff，issue #517） | BacktestMarketView.java:137 cacheKey 仅 symbols+区间无世代，仅 TTL 180s 防陈旧 | 回移 #517 世代刷新重试与区间前缀缓存身份（或 javadoc 登记有意偏差）；评估 assert_usable 健康闸 | verified |
| 16 | `app.backtest.BacktestJobExe` | `+raw = f"...|{regime_filter}|{position_policy}|{position_policy_params}|force={force}"`、`+_MAX_ACTIVE_JOBS=32 → raise WorkBusyError`、`+def _get_opt_bool(key)`（注释：否则 stream/cancel 两端 job_key 不一致停止按钮失效）、strategy.py `+evidence: dict|None` 入 StrategyBacktestResult、`+config map 增 position_policy/asset_type`（api/backtest.py + strategy.py 9e91bd6c97d3 路径 diff） | BacktestJobExe.java:91-92 经 BacktestRequests.canonicalKeyPayload（旧字段序）；config map 无新键 | 回移 job key 字段序/布尔解析对齐与结果 config map 新键；移动止盈显式报错语义对齐（上游已由静默钳制改 `_err("移动止盈回撤…不能大于激活涨幅…")`） | verified |
| 17 | `app.backtest.BacktestRequests` | `+position_sizing: Literal["equal","score_weight","policy"]`、`+position_policy: str|None`、`+position_policy_params`、stream 签名 `+force: bool = False`（两处）、`+raise HTTPException(400,"回测参数必须是有效 JSON")`、`+_get_opt_bool`（api/backtest.py 9e91bd6c97d3 路径 diff） | BacktestRequests.java:257-259 仅接受 equal|score_weight；无 policy/force/JSON 校验 | 回移新请求字段与校验；"policy" 档在 Java 引擎未实现前显式拒绝而非静默按 equal | verified |
| 18 | `adapter.web.tsp.BacktestTspController` | `-@router.get("/optimize/stream")` → `+@router.get("/optimize-robust/preview")`/`+@router.get("/optimize-robust/stream")`、`-@router.post("/optimize/cancel")` → `+@router.post("/optimize-robust/cancel")`、`+@router.get("/walkforward/preview")`、`+@router.get("/strategy/runs/{run_id}/evidence")`、run/stream 响应 `_stamp_daily_data`（api/backtest.py 9e91bd6c97d3 路径 diff） | BacktestTspController.java:46-47 仍 /optimize/stream 501 占位 + /optimize/cancel 旧形状（:45/:208 的 strategy/evidence 是本仓 VT evidence 面，非上游同路径） | 回移端点更名/新增端点占位与 daily_data_revisions 字段（501 形状也跟上新路径名） | verified |
| 19 | `domain.backtest.StrategyBacktestService` | matrix.py 同 #12/#13（除权参考价、GEM pre-registration、LOADER v5、302 前缀）；strategy.py `+build_minute_entry_reference(market_data.close)`、`+evidence` 字段、移动止盈显式 `_err`（9e91bd6c97d3 路径 diff） | StrategyBacktestService.java:281 `LimitLockFlags.compute(...)` 现算 + :43-44 ma5/ma10/20 参考列直接消费旧口径 | 优先回移涨跌停参考价修正与 GEM/板块前缀口径，maN 剔除当根收盘与移动止盈校验随后 | verified |
| 20 | `domain.factor.FactorRegistry` | `+lang: str = "dsl"` 入 FactorSpec、`+_PREVIEW_REGISTRY: ContextVar`、`+def isolated_registry()`、register/get/unregister 改 `_active_registry()`；scoring.py `+compile_python_expression_cached(spec.formula_text)`、`+key = cache_key(...)`、`+staged_temps` 分阶段临时列剔除（registry.py blob diff +31/-7、scoring.py blob diff） | FactorSpec.java grep lang = 0 命中；FactorRegistry.java grep preview/isolated/ContextVar = 0 命中；FactorMaterializer 自认 to_spec 对应物 | 回移 FactorSpec.lang 契约（Java 对 lang=python 定义先 fail-closed 拒绝）并评估临时列剔除对帧形状影响 | verified |
| 21 | `domain.factor.FactorBacktestService` | `+std = float(np.std(rets, ddof=1))  # 样本标准差, 与 engine 的 Sharpe 口径一致`（分组）、`+ls_std = float(np.std(ls_ret, ddof=1))`（多空）、`+_SNAPSHOT_MAX_ATTEMPTS=3` + `_with_snapshot_retry` 包裹 run/run_batch（backtest/factor.py blob diff） | FactorBacktestService.java:625-626 `Math.sqrt(sse / n)`（ddof=0）、javadoc:30 明写 ddof=0——sharpe 值将系统性分歧 | 回移 ddof=1 口径（NumericCompat 换样本标准差 + 更新 javadoc/对拍金样）；快照重试按需评估 | verified |
| 22 | `domain.factor.CustomFactorSpecs` | store.py `+lang = str(definition.get("lang","dsl")).strip().lower()`、`+if lang not in ("dsl","python"): raise ValueError`、`+warmup_bars=max(declared_warmup, compiled.warmup_bars)`；api/factors.py `+"status": status_by_id.get(spec.id)`、FormulaValidateRequest `+lang: str = Field(default="dsl", pattern="^(dsl|python)$")`、`+.filter(pl.col("ic").is_not_null() & pl.col("ic").is_finite())`、`+def _strategy_references_factor`（精确等值替代子串）（两文件 blob diff） | CustomFactorSpecs.java:110-122 to_spec 仅 status/stability 投影，无 lang——python 定义将按 DSL 编译误拒 | 回移 lang 校验与 fail-closed（对 python 定义显式拒绝并提示）；引用扫描精确匹配与 status 下发按端点面跟进 | verified |
| 23 | `adapter.web.tsp.FactorBacktestTspController` | `return asdict(result)` → `return _stamp_daily_data(result)`（factor_run/factor_batch 等多路径）、`+admit_request(request, COOKIE_NAME)`、`+except EnrichedGenerationUnavailableError → 400 "行情数据正在更新(盘中实时刷新), 请稍后重试"`、`+end = req.end or cn_today()`（api/backtest.py 54ef03ac7 blob diff +375/-136） | FactorBacktestTspController.java:26 响应形状钉在 `asdict(FactorResult)/asdict(FactorBatchResult)`，无 daily_data_revisions | 回移 daily_data_revisions 字段与世代冲突 400 映射（无盘中刷新可登记偏差但字段形状需补齐） | verified |
| 24 | `scripts/sidecar/mining_worker.py` | worker.py `+from app.factors.ext_factors import ensure_synced`、`+ensure_synced(data_dir)`（注释：不同步时挖掘请求携 ext 因子被拒 unknown mining factors）；mining_runtime.py `-"score": _mean_or_none(sharpes)` → `+"score": _robust_or_none(sharpes)`、`+"oos_worst_sharpe": min(sharpes) if sharpes else None` + schema 增列、`+"refinement": refinement_summary` 入 summary、`+def _refine_champion_weights`（两文件 54ef03ac7 blob diff） | scripts/sidecar/mining_worker.py:280-297 build_runtime 仅 load_into_registry，无 ensure_synced；Java summary/candidates 解析未适配新列 | sidecar build_runtime 补 ensure_synced(data_dir)；mining 结果新列/稳健分口径/refinement 键需 Java 消费侧同步适配 | verified |

## 复核校正（不改分类，如实记录）

1. **#11 BacktestEngine 明细写「三条路径对称」**：重跑 grep 实为 **2 处**买入路径闸（HEAD engine.py L1110 与 L2121，`grep -c 'entry_fill == "close_t" and bool(matrix.limit_up_locked'` = 2）。封板闸存在性与本仓缺失结论不变，仅路径数措辞校正。
2. **#8 MonitorOptionsExe**：上游键名口径漂移属实，但本仓空集实现（MonitorOptionsExe.java:55-56）当前输出不受影响——分类维持 needs_backport（M5/M6 接线前必须对齐），已在明细表标注「潜在契约面」。
3. **基线性质说明**：原 evidence 中 54ef03ac7「非本仓祖先」与 9e91bd6c97d3 的用法经复核均属实（前者 `git merge-base --is-ancestor` exit 1 需 blob-to-blob，后者为本仓提交含旧 subtree 树用路径式 diff）。

## 高频主题（回移排期建议）

- **A. 涨跌停/除权参考价口径族**（#1/#3/#4/#5/#12/#13/#19，7 条）：302 前缀、GEM 2020-08-24 回溯、注册制无涨跌幅窗口、除权参考价÷当日复权比、maN 剔除当根收盘——全部直接改变回测成交判定与连板数值，建议作为第一优先级打包回移 + 升矩阵缓存版本 + Golden 回归。
- **B. 回测撮合与任务契约族**（#11/#14/#15/#16/#17/#18，6 条）：close_t 封板闸、期末强制落账、sharpe ddof=1、daily_data_revisions 戳与换代失效、/optimize-robust 端点更名、position_policy/force 请求面——第二优先级，改变回测数值与 API 契约。
- **C. 因子 lang=python 族**（#20/#21/#22/#23，4 条）：FactorSpec.lang fail-closed、materialize 缓存/临时列剔除、sharpe ddof=1、daily_data_revisions 响应戳。
- **D. 监控与自选契约族**（#6/#7/#8/#9/#10，5 条）：watchlist enriched 契约、ETF reconcile、消息命中前置格式、includes_today 休市闸。
- **E. 单点**：#24 sidecar ensure_synced（影响手动挖掘携 ext 因子请求）。

## 与遗留工单的关系

- 工单 1（TSP 79 条 port-trace 回移植复查）→ 本报告即交付物，收口。
- 工单 2（Java 启动补种）→ commit `af256dfaf` 完成，收口（详见 checkpoint「复查结果 2026-11-09」）。
- 工单 3（五设置 tab 移植）→ commit `6d62df638` 完成，收口（同上）。
- 工单 1 收口不等于回移完成：上表 24 条回移工作转为后续逐条工单（按 A→B→C→D→E 排期）。
