# TSP 上游增量漂移登记 2026-11-11

> **范围**：tick-stock-panel subtree `b8303417f`（checkpoint 2026-11-09 锁定）→ `5f18fa9c1`
> （v0.3.35+，20 commits / 178 files）。上一轮 24 条 `needs_backport` 已在 2026-11-09
> 全量回移收口（见 `backport-review-2026-11-09.md`），本文件只登记**这次 pull 新引入**的
> 增量漂移，不复述旧账。
>
> **基线纪律**：vendor 侧结论一律 `git diff b8303417f tsp/main -- <path>`；Java 侧结论
> 以 grep/读源码为准，不用推断。

## 统计

| 判定 | 条数 | 说明 |
|---|---|---|
| **已回移（needs_backport）** | 7 | 因子预热链、sidecar registry 装载顺序、自选跨分组转移、因子/信号归档族、策略池 v2、矩阵特征支持注册因子、信号保存 created_at/archived 治理 |
| **结构性不存在（none）** | 4 | Java 架构无对应机制，不是缺口 |
| **新增功能（P1，未移植）** | 1 | 上游新增产品能力，本仓未实现，登记待排期 |
| **契约面已对齐（compatible）** | 3 | 上游改动与我方现有语义等价 |
| 合计新增面 | 17 | 其余 163 文件的改动落在未移植面（AI/升级/screener UI/分钟K修复等）；同轮复核把 2 条原 P1 降为「结构等价无需改」 |

## 一、已回移（needs_backport）

### 1. 因子预热沿依赖链累加 — `factors/registry.py`、`factors/dsl.py`、`api/factors.py`

上游把预热从「各引用因子 `warmup_bars` 声明值取 max」改为
`factor_warmup_bars()` **沿公式路径累加**（新增 `FactorSpec.input_windows` /
`declared_warmup` / `factor_calculation_order()` / `missing_factor_ids()`）。

差异面：77 内置因子中 **39 个**声明值与链式值不同。典型：

| 因子 | 旧（声明） | 新（链式） | 成因 |
|---|---|---|---|
| `ma20_bias` | 1 | 20 | 输入 `ma20` 需 20 根 |
| `momentum_60d` | 1 | 61 | 自身窗口 n+1 |
| `macd_hist` | 1 | 35 | 形成指标本身需 35 根 |
| `rsi_14_delta_5d` | 6 | 20 | 子输入 `rsi_14`(15) + 本层 5 |

**本仓影响**：目录端点下发的 `warmup_bars` 被前端直接展示（`FactorLibrary.tsx`
「预热 N 日」/`DefinitionPicker.tsx`「预热 N bars」）——旧值会把 `ma20_bias` 显示成
「无预热」，是**用户可见的错误**。

**回移**（commit `8b64c4d77`）：
- `FactorSpec` 增 `inputWindows`（每列额外根数）+ `declaredWarmup`，保留 17 参兼容构造
- `FactorDsl.collectInputWindows`（`collect_windows` 对偶）：沿时序算子把 `n` 累加到
  子树列；嵌套窗口累加（`ts_mean(ts_sum(close,5),3)` → `close` 需 8）
- `FactorRegistry.warmupBarsOf` / `calculationOrder`：拓扑序链式累计 + `_INDICATOR_HISTORY` 表
- `CustomFactorSpecs.toSpec` 把编译产物窗口写入 spec；`FactorTspController` 改链式口径
- 新增 `FactorWarmupChainTest` 11 项，数值逐条对齐上游真跑

**未回移的子项**（登记）：上游 `missing_factor_ids()`（校验所选因子及其依赖，保留普通
行情/指标输入列）——本仓现有「不在目录即 400」的校验更严格，且属主隔离已使未知 id
与越权同话术（不泄露存在性）。`factor_dependencies()` 改为只返回叶输入——本仓
`dependencies` 本就是展开到 base 列后取叶，语义等价。

### 2. sidecar registry 装载顺序 — `factors/store.py`、`backtest/worker.py`

上游新增 `load_runtime_registry(data_dir)`：**先 `ensure_synced(data_dir)` 再
`load_into_registry(data_dir)`**，并在 `load_into_registry` 内把「固定 3 轮重试」改为
「有进展就继续、无进展就记录剩余错误」。

**本仓影响**：`scripts/sidecar/mining_worker.py` 原顺序是**先 load 后 sync**——自定义
因子若引用 `ext_` 列，加载时该列尚未注册，会被当作「未知列」静默跳过（fail-open 掩盖）。

**回移**：`build_runtime` 改用 `load_runtime_registry`；sync 异常时回退纯
`load_into_registry`，保无 ext 因子的基础挖掘面可用。

### 3. 自选跨分组批量移动/复制 — `api/watchlist.py` + `services/watchlist.py`

上游新增 `POST /api/watchlist/groups/{source}/transfer`（体
`{target_group_id, symbols, action: move|copy}`）与 `transfer_members`：一次保存整批
成员关系，**全或无**（过期来源/选择不产生部分写入）；`all` 来源仅可 copy、
`ungrouped` 来源仅可 move；changed = 实际变更条数。

**为何必须跟着 pull 落地**：vendor 前端已随本次 subtree pull 带入
`WatchlistGroupTransfer.tsx`（分组栏「批量分组」按钮直调该端点）——后端不补则
**用户点按钮即 404**。这不是可选项，是 pull 的配套义务。

**回移**：
- `WatchlistExe.transferMembers`：上游校验序逐条对齐（action/symbols 空校验 →
  来源=目标 → all/ungrouped 约束 → 目标组存在性 → 全量预检「仍在自选 + 确属来源」
  → 单事务批量写）；move 摘来源标签、copy 全保留；已在目标组内幂等（changed=0）
- `WatchlistTspController` 增 `/groups/{groupId}/transfer`（snake_case 契约键）
- `WatchlistErrors.transferRejected`（固定文案，无用户输入回显）
- `WatchlistApiFlowTest` @Order(14)：copy/move/幂等/全或无/来源约束/参数校验 14/14 绿

### 4. 因子/信号归档族 — `api/factors.py`、`api/signals.py`、`api/backtest.py`

上游新增可逆归档标记：只影响因子库/信号库与选择器可见性，<b>不注销注册表、不影
响计算</b>——已引用归档定义的策略/信号/评分列照常计算（与 status 生命周期正交：
retired 是终态停用，archived 是展示层归档）。

**为何必须跟着 pull 落地**：vendor 前端已随本次 pull 带入两处真实按钮——
`FactorLibrary.tsx` 因子库「档案库」视图与归档/恢复按钮（调
`POST /api/factors/custom/{id}/archive|unarchive`）、`custom/signals/Page.tsx`
信号归档按钮（调 `POST /api/custom-signals/{id}/archive|unarchive`）。后端不补
则用户点击即 404。

**回移**：
- 因子侧：V35 迁移（custom_factors + archived/archived_at）→
  `CustomFactorRepository.setArchived`（标记位写，不触 status/version）→
  `CustomFactorExe.setArchived`（404 语义）→ `FactorTspController`
  archive/unarchive 端点 + `/api/factors` 目录 `archived` 字段（内置恒 false）+
  `/api/backtest/factor/columns` 列目录 `archived` 字段（ MiningWorkbench
  `selectableDefinitions` 消费）
- 信号侧：`CustomSignalTspController` archive/unarchive（JSON 文件透传面改
  archived/archived_at/updated_at 写回）+ `SignalErrors`（NOT_FOUND 登记 404）
- 测试：`FactorPlatformApiFlowTest` @Order(13) 归档往返（归档后 run 仍 200——注
  册表不断）、`ParitySweepFlowTest` 信号归档往返；13/13 + 6/6 绿

**未随动的上游子项**（登记）：`api/signals.py` save_signal 的 created_at/archived
「载荷未携带保留盘上原值」治理——本仓信号保存为契约体透传（前端全量回传），无
缺省静默翻转面；`definitions.py` catalog 的 archived 披露随自定义信号接线面跟进。

### 5. 策略池 v2 — `api/strategy_pool.py` + `services/strategy_pool.py`（632 行新子系统）

上游把策略池从 v1（localStorage 本地实现）**迁移为后端权威**：池（参与扫描的策略
ID 有序列表）+ 策略库元数据（按策略 ID 的分组/归档/加入时间）+ 分组定义，14 个端点。

**为何必须跟着 pull 落地**（比前两族更重）：这不是「新增功能按钮」，而是**既有能力
的后端化**——vendor 前端 `useStrategyPool` 已整体改调 `/api/strategy-pool`，本地只剩
一个降级影子；后端不补则 Screener 页的策略池功能**从可用变为不可用**（每次进入页面
都拉 404，池勾选/分组/归档全部失效）。原判 P1 待排期属低估，实测前端数据流后升级。

**回移**：
- V36 迁移：`strategy_pool_state`（per-user 单行 jsonb 三段 groups/pool/meta + revision
  ——上游单用户 JSON 文件的全量读写模型忠实保留，操作几乎全是整体替换，不拆表）
- `StrategyPoolExe`：状态机逐条对齐上游——池重复拒绝/`only_if_empty` 迁移上载/
  `expected_revision` 乐观锁/已归档禁入池；归档移出池且可逆、恢复**不自动回池**；
  分组 casefold 去重、删组摘标签转未分组、重排集合一致性；`snapshot()` 惰性登记
  `added_at`（「按加入时间排序」对新策略立即生效）
- `StrategyPoolTspController`：14 端点（snake 契约键与前端 `api.strategyPool*` 逐字
  对齐）；ValueError→400、KeyError→404（`StrategyPoolErrors` + 状态码登记）
- `/api/strategies` 列表与详情附 `library` 字段（`group`/`group_name`/`archived`/
  `archived_at`/`added_at`——前端 `selectableStrategies` 过滤与排序的消费点）
- `StrategyPoolApiFlowTest` 7 项：惰性登记幂等/池顺序与去重/乐观锁/only_if_empty/
  归档禁入池与恢复不回池/discard/分组全生命周期/library 字段/per-user 隔离/401

**登记偏差**：上游写盘时同步 `ui_prefs.strategy_pool` 影子（降级回滚旧前端）并从
偏好/v1 文件种子迁移——本仓无偏好影子面与 v1 历史文件，空池起步；降级链由 vendor
前端 `maybeUploadLegacy` 经 `PUT /entries only_if_empty=true` 上载 localStorage 旧池
闭环（该路径已在测试覆盖）。`restore_snapshot`/备份恢复复用面（上游备份包内）本仓
备份子系统未移植，随该面排期。

### 6. 矩阵特征支持注册因子 — `backtest/matrix.py` `_registered_matrix_feature`

上游给 `matrix_feature()` 加了注册因子分支：`factor_rank_research` 的 scoring 因子
不再限于硬编码内置列名，自定义（uf_）/复合（cf_）因子可作为截面评分因子（物化后
按 (asset,time) 格取数）。

**本仓影响**：`FactorRankResearchStrategy.feature()` 此前只认约 25 个内置列名，传用户
因子直接 `unsupported factor` fail-closed——即用户无法在因子排名策略里用自己定义的
因子。

**回移**：
- 新增 `RegisteredFactorFeatures`（`_registered_matrix_feature` 对偶）：把候选
  `StrategyWindow` 集反构成 `FactorMatrix`（行序 (symbol,date) 升序；列 =
  `FactorInputs.PANEL_COLUMNS` 与窗口 bar 的交集，OHLCV 走 `F32.cast` 与内置列同口径），
  交给 `FactorMaterializer` 沿依赖链物化，取各标的窗口**末根**（= as_of）的值。
- `FactorRankResearchStrategy`：新增携带 `FactorRegistry` 的构造器（默认构造保留
  内置注册表，单测/无 Spring 场景不受影响）；`feature()` 改为双路——注册因子走物化
  取值，内置面板列仍走窗口访问器（零物化开销，两路同值）。
- `ScreenerBeansConfig`：`FactorRankResearchStrategy` 注入**共享** `FactorRegistry`
  单例（含运行期注册的用户因子）；其余 25 个 builtin 无注册表依赖照旧。
- `RegisteredFactorScoringTest` 5 项：内置列路径不变（回归护栏）、自定义 DSL 因子与
  等价内置列**同分**（实证两条路径口径一致）、复合因子经成员求值、未知因子仍
  fail-closed、空窗口返回空信号。domain 策略/因子面 195/195 绿。

**实现偏差**：上游在「全市场 × kline_valid 格」矩阵上物化再按格取数；本仓窗口已是
「候选 symbol × as_of 前缀」，故反构面板后取末根——时序算子仍在完整前缀上滚动
（不是只在截面那一行求值），语义等价。

### 7. 信号保存的 created_at / archived 治理 — `api/signals.py` `save_signal`

上游把 `SignalModel` 加了 `archived` / `archived_at` / `created_at` 三个可空字段，并在
`save_signal` 里**服务端裁决**而非透传：`archived` 为 None（载荷未携带）时保留盘上原值
——注释写明「编辑旧载荷 → 保留盘上原值，不会被默认值静默取消归档」；`created_at`
缺失或为空时沿用盘上值、新建才补写。

**本仓影响**（前一轮误判为「无缺省翻转面」，复核实为真实缺口）：本仓 `save` 是纯
Map 透传，而 vendor `AddFactorSignalDialog` 用**固定 id**（`f_{factor_name}`）做 upsert
且载荷只带 id/name/kind/enabled/conditions：

| 场景 | 纯透传后果 |
|---|---|
| 已归档的 `f_momentum_20d` 再从因子行「存为信号」 | 载荷无 `archived` → 盘上归档位被整体丢弃，信号从档案库**静默复活** |
| 编辑保存（`CustomSignalDialog` 回传整对象） | 本仓不刷新 `created_at`，旧定义永远缺该键 → 列表按 `created_at` 倒序时**沉到末尾** |

第一条是用户可见的语义错误（归档失效），不是「形状演进由前端自治」能覆盖的。

**回移**：`CustomSignalTspController.save` 增治理段——先读盘上现有定义，`archived`
取「显式携带值 ?? 原值」，归档写/沿用 `archived_at`、恢复置 null；`created_at` 取
「载荷值 ?? 盘上值 ?? 补写」，保证时间不漂移。`setArchived` 同步补「旧定义缺
`created_at` 时补写」（上游 `_set_archived` 同）。`ParitySweepFlowTest` 增
`customSignalSaveGovernsCreatedAtAndArchived` 6 段断言（新建补写 / 归档后缺省载荷
不复活 / 归档时间不清空 / created_at 不漂移 / 显式 false 才恢复 / 列表带排序键）。

## 二、结构性不存在（none，非缺口）

| 上游改动 | 为何本仓无对应面 |
|---|---|
| `factors/dsl.py` 临时列提取从「仅 cross 算子」扩到「TS 算子也提」（Polars 嵌套窗口静默全 null） | Java 用 `FactorExpression` 显式 `double[]` 求值（`FactorMatrix` 段索引），**不存在 Polars 嵌套窗口**；`FactorExpression` javadoc 已记载「两阶段临时列物化在 Java 显式求值下天然成立」 |
| `strategy/scoring.py` 按依赖深度分层物化 + 剔除中间列 | 同上；本仓 `FactorMaterializer.ensure` 递归按引用链物化，中间列本就不落对外帧 |
| `backtest/engine.py` + `strategy.py` 共享矩阵缓存剔除 `ext_*` 字段（改策略现场注入） | 本仓 `BacktestMarketView` 是 enriched 分区面板（`StrategyBar`），**无 parquet/mmap 共享矩阵缓存**，无「无关策略残留扩展字段拖垮缓存」的载体；且矩阵特征当前不支持 `ext_` |
| `factors/py_expr.py` 补 `shift/diff/pct_change` 滞后窗口统计 | 本仓 lang=python 定义在注册/规格转换面 fail-closed 拒绝（C 组已登记），无 Python 求值链 |

## 三、新增功能（P1，未移植，登记待排期）

| # | 上游能力 | 落点 | 本仓现状 | 备注 |
|---|---|---|---|---|
| 1 | 策略池备份恢复面（`restore_snapshot` 内的池快照回填） | `config_backup` 子系统 | 本仓备份子系统整体未移植；策略池 v2 后端已回移（见 §一.5），恢复面随备份子系统一起排期 | 唯一剩余 P1 |

### 已核实「无需改」（原登记为 P1，复核后为结构等价）

| # | 上游能力 | 落点 | 本仓现状 |
|---|---|---|---|
| 1 | 自选行情**去重**（修重复显示） | `api/watchlist.py` `_latest_watchlist_rows` + 末尾 `unique(subset=["symbol"])` | 本仓 enriched 按 symbol 一对一取行，**结构上无双行**（`WatchlistEnrichedQryExe` 按 symbol 逐只构建，实测代码确认） |
| 2 | screener 名称**按行补齐**（缓存已有 name 列但部分为空） | `services/screener.py` `_join_instruments` | `ScreenerRows.row` 恒填 `name=null`，名称由 Exe 侧 `namesBySymbol` 批量覆盖（缺位保留 null）；本仓名称在 enriched 出口统一覆盖一次，无「缓存部分名」中间态 |

## 四、契约面已对齐（compatible）

| 上游改动 | 本仓对应 |
|---|---|
| `api/backtest.py` `/factor/columns` 增 `archived` 布尔 | 已随归档族回移（`FactorBacktestTspController` columns 端点下发） |
| `api/factors.py` `list_factors` 的 `dependencies` 改为 `factor_dependencies([id]) if spec.inputs else []` | 本仓 `dependencies` 已展开到叶（等价） |
| `backtest/factor.py` 装载列由「硬编码补 `consecutive_limit_ups`」改为「按 `factor_calculation_order` 反查 `ENRICHED_STORAGE_COLS`」 | 本仓 `FactorPanelLoader` 一次构造 47 列超集，等价覆盖 |

## 五、未纳入本轮的其余 163 文件

落点与本仓移植面无关：`ai_codex_tools` / `ai_provider` / `codex`（Codex 策略迭代，本仓未接）、
`upgrade_guard` / `config_backup` / `resource_bundle`（桌面端升级与备份）、`kline_sync` /
`minute_gaps` / `minute_shared_pull`（分钟 K 拉取修复——本仓数据面由 sidecar 负责）、
`tdxquant/probe`、`ext_data` 系列（扩展数据表单/调度）、前端策略池/图表/设置面板 UI。
按需在后续 checkpoint 逐项评估。

## 复盘：本轮判定方法

1. **先算增量面**：对 `port-trace.yaml` 每条 `upstream.path` 跑
   `git diff b8303417f tsp/main -- <path>`——79 条里 **53 条零漂移**，26 条有新改动。
2. **再判实质**：对每条改动读 diff 找「语义/契约」变更，不看纯重构与文案。
3. **最后验本仓**：grep/读 Java 对应实现，确认是「缺口」还是「架构上不存在」。
   后者一律登记为 none 并写明理由——不能因为 Java 没有这个函数就当成漏移植。

教训：第 2 步里 `registry.py` 的预热字段改动看着像「新增可选参数」，实际改变的是
**全部 39 个内置因子的对外数值**。判定必须走「改动落在哪个消费面」，不能只看 diff 形状。
