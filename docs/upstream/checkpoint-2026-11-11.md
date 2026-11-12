# 上游 checkpoint 2026-11-11（增量同步 + AgentScope 升级）

> 距上次同步 2026-11-09 两天：tick-stock-panel **+20 commits**（v0.3.34+→v0.3.35+）；
> agentscope-java 2.0.3→**2.0.4**（月度节奏）。本 checkpoint 为执行记录，增量漂移
> 17 条判定见 `drift-review-2026-11-11.md`，锁定前滚注记见 `upstream-lock.yaml`。

## 决议

| 上游 | 基线→新头 | 决议 |
|---|---|---|
| tick-stock-panel | b8303417f→5f18fa9c1 | **subtree pull 执行**（20 commits / 178 files；我方 41 处 vendor 直改与上游交集 5 文件，2 真冲突均为「双方同点新增」两侧全保留）；vendored tsc 绿；七族增量回移（见下） |
| agentscope-java | 2.0.3→2.0.4 | **BOM 升级**（73 commit；直接受益 #3214 明文请求改 HTTP/1.1——JDK HTTP_2 h2c upgrade 会让 vLLM/uvicorn 类服务丢 POST 请求体；#3156 模块化 core、#3236/#3220 JDBC 版本原子写；编译零破坏，#2796 schema 锁仍在 main，app 层预热模式保留） |
| vibe-trading | +1671 commits | **保持**：sidecar 消费面为 MCP/REST 契约（M5/M6 挂载），无源码移植面；大版本漂移待下次挂载评估 |
| daily_stock_analysis | +77 commits | **保持**：过渡期 sidecar（M5 评估退役），无移植面 |
| cola | 分支消失 | **登记**：远端已无 spring-boot-4 分支（ls-remote 仅 master/before-jdk17/jdk17-dev）；当前基线 commit 仍在本地库可用，升级窗口需先确认分支去向（lock note 已记） |
| financial-api | docs@2026-09-15.1 | **保持**：权威源在线站（fuyao.aicubes.cn/docs），消费面无告警；下次 checkpoint 重新抓 llms-full 比对 |

## TSP 增量七族回移（20 commits 落我方移植面的全部实质漂移）

1. **因子预热沿依赖链累加**（commit `8b64c4d77`）：上游 `factor_warmup_bars` 把预热
   从「声明值取 max」改为沿公式路径累加——77 内置因子 39 个数值变化（`ma20_bias`
   1→20、`momentum_60d` 1→61）。旧值被前端「预热 N 日」直接展示（错显「无预热」）。
   回移：`FactorSpec.inputWindows/declaredWarmup` + `FactorDsl.collectInputWindows`
   （嵌套窗口累加）+ `FactorRegistry.warmupBarsOf/calculationOrder`（拓扑序 + 指标
   历史表）；目录端点改链式口径；`FactorWarmupChainTest` 11 项逐值对齐上游真跑。
2. **sidecar registry 装载顺序**（同 commit）：上游 `load_runtime_registry` 先
   `ensure_synced` 再 load——引用 `ext_` 列的自定义因子在旧顺序（先 load 后 sync）
   会被静默跳过；`build_runtime` 改用上游函数，sync 失败回退纯 load 保基础挖掘面。
3. **自选跨分组批量转移**（commit `f8e43f483`）：vendor 前端已带入「批量分组」按钮
   （`WatchlistGroupTransfer`），不补后端即 404。`transferMembers` 全或无 + move/copy
   语义逐条对齐；FlowTest @Order(14) 14/14 绿。
4. **因子/信号归档族**（commit `3f3c7189a`）：vendor 前端已带入因子库「档案库」视图
   与信号归档按钮。V35 迁移 + archive/unarchive 端点 + 目录 `archived` 字段；
   归档不注销注册表（归档后 run 仍 200）；13/13 + 6/6 绿。

## 端点对表（本轮新增的机械化检查）

本轮两次踩到同一类缺陷——**vendor 前端已改调新端点、后端没有 → 功能回退**
（自选 transfer、因子/信号归档族、策略池 v2 都是这个模式，其中策略池最重：v1
localStorage 迁到后端权威，不补则 Screener 池功能从可用变不可用）。

为此新增三个脚本（`scripts/dev/`）：
- `check-endpoint-coverage.py`：前端 /api/* 调用 vs 后端已挂载端点全量对表
  （当前 265 vs 295，缺 57 条——后两类见下）
- `check-pull-endpoint-delta.py`：只看**本次 pull 新增**的前端调用（对比基线提交
  的前端端点集合）→ 缺失项即 pull 造成的功能回退。**本轮结论：新增 20 条，缺失 0**
  （strategy-pool 族 4 条为本轮所补；其余 ai/reports、research sessions、knowledge、
  track、upstream 为本仓既有面）
- `unported-endpoints-report.py`：把存量缺口按「页面是否真的会调」分级，生成
  `unported-endpoints.md` 登记表 + `unported-live-baseline.json` 守线基线。
  **本轮结论：57 条存量缺口，LIVE 52 / DORMANT 5**（全部为基线既有，pull 新增 0；
  其中 AI 助手 5 条 + `settings/ai/test` 1 条已于 2026-11-12 回移消除（64→57），
  另修掉脚本 `path=` 首参漏判（`intraday/stream` 误报），见 m10b-assistant-deviations）
  - **LIVE**（有页面/组件真调用，点了 404）集中在：模拟盘 11、ext-data 8、
    设置中心 6、guardian 4、upgrade-guard 4
  - **DORMANT**（只在 api.ts 声明、无调用方）5 条，不影响用户

基线取值的坑：`b8303417f` 是上游仓库提交（subtree squash 惯例），树根 = 上游仓根，
**无 `external/tick-stock-panel/` 前缀**——取基线须用 `frontend/src`（与
backport-review-2026-11-09 记录的 blob-to-blob 同源）。首次用带前缀路径取到 0 条，
误报「83 条全是新增」。

**端点脚本自身的判定缺陷（2026-11-12 复核修，共六处）**：

前两处本轮修；后四处是 2026-11-12 复审发现的，**全是漏报（把真实缺口算少）**——
比误报危险：误报会让人去「修」已经能用的端点，漏报则让一整族 404 长期不可见。

1. 只匹配裸 `@XxxMapping`，漏掉 `@org.springframework.web.bind.annotation.PostMapping`
   这类全限定写法（5 个 Controller 混用）→ 22 处已实现端点被误报缺失（83→64）
2. 调用方判定只看 `api.<name>` 包装，漏掉自带 fetch 的扩展模块
   （`custom/assistant/client.ts` 明确「不修改核心 api.ts」）→ 5 条在用的端点被误判成
   死代码（LIVE 52→59）
3. **`${encodeURIComponent(id)}` 整条丢失**：前端路径字符类 `[A-Za-z0-9_/{}.:${}-]+`
   不含圆括号。`lib/api.ts` 里这种插值有 **100 处**，覆盖 `/financials/metrics`、
   `/ext-data/{}/series`、`/backtest/strategy/runs/{}/evidence` 等大量真实调用面。
   它们一直被当成「不存在」（缺口 57→100）
4. **只比路径、不比 HTTP 方法**：`GET /api/settings/preferences/{name}` 这一个通配 GET
   曾把 **46 个偏好写开关**（`PUT /settings/preferences/*`，全站绝大部分设置项）全部
   判成「已实现」。实测后端只有 2 个 PUT（`nav-order`/`nav-hidden`），其余 44 个
   落在 404/405（缺口 100→162，LIVE 52→150）
5. **逐行解析 api.ts 方法块**：路径常写在箭头函数体下一行，逐行扫描会把路径挂到上一个
   方法名上，262 个方法只认出 30 个 → 调用方判空 → 150 条 LIVE 塌成 16 条
6. **`async *name(...)` 不被识别为方法边界**（async generator）：整段并入上一个方法，
   动词与路径都记到错误的方法名下——报出「DELETE /api/financials/analyze」这种
   **根本不存在**的端点，同时把真端点 `POST /api/financials/analyze` 吃掉。
   正则补 `(?:async\s+\*?\s*)?` 后，缺口 58→52（6 条是凭空捏的）

修法：三脚本的前端抽取统一到 `scripts/dev/api_surface.py`（唯一实现）：
- 路径抽取改**字符扫描**（剥注释 / 只认字符串字面量内 / `${...}` 配平折 `{}` /
  紧跟非 `/` 的插值是 query 后缀直接截断）
- 端点身份改为 **(HTTP 方法, 路径) 二元组**；api.ts 按块解析取 `method:`，缺省 GET
- 自建 fetch 的动词静态不可知 → 登记 `'*'` 并在比对时放宽（宁可漏报不伪造缺口）
- `scripts/dev/test_api_surface.py` 15 条用例逐条锁住上述漏判，CI `endpoint-guard`
  job 先跑它再跑 `--check`
- 基线重写改显式 `--write-baseline` 并打印差量（基线是「已接受的欠债」，改动须留痕）

**方法论教训**：这六个 bug 的共同形态是「工具的沉默」。每次都是先不信列表、拿真实
代码对照，才发现数字是错的。所以抽取器现在自带回归测试并进 CI——不是为了让工具更
正确，而是为了让它的错误**当场可见**而不是在下一轮变成一句「已实现」。

三级检查各自回答一个问题，互为补充：
| 脚本 | 问题 | 触发时机 |
|---|---|---|
| `check-pull-endpoint-delta.py` | 本次 pull 有没有引入新缺口 | 每次 pull |
| `unported-endpoints-report.py --check` | 存量 LIVE 缺口有没有恶化 | 每次 CI |
| `check-endpoint-coverage.py` | 全量缺口面有多大 | 人工排查 |

后续每次 pull 后跑 `check-pull-endpoint-delta.py`，缺失非 0 即 pull 的配套义务未完成
（已写入 upstream-lock.yaml 的 `verify` 清单）。

## 判定方法论（drift-review §复盘）

- 79 条 port-trace 增量面：`git diff b8303417f tsp/main -- <path>` → **53 条零漂移**，
  26 条有新改动（各 1 文件）
- Java 侧负向核实区分「缺口」与「架构上不存在」：DSL 分阶段临时列（Polars 嵌套
  窗口规避）与矩阵缓存 ext 隔离在 Java 显式 double[] 求值/无 parquet 共享缓存下
  **结构性不存在**，登记 none 而非误判漏移植
- 「vendor 前端已带入按钮 → 后端必须跟」是本次新增的判定维度：transfer 与归档族
  原判 P1 待排期，实证按钮 404 后升级为本次必做

### 5. 策略池 v2（commit 见下）

上游把策略池从 v1 localStorage **迁移为后端权威**（632 行新子系统，14 端点）。vendor
`useStrategyPool` 已整体改调 `/api/strategy-pool`，后端不补则 Screener 策略池功能
<b>从可用变不可用</b>（原判 P1 待排期属低估——实测前端数据流后升级为必做）。
回移 V36 迁移 + `StrategyPoolExe`（状态机逐条对齐：重复拒绝/only_if_empty/
expected_revision 乐观锁/归档禁入池/恢复不回池/分组 casefold 与删组摘标签/惰性登记
added_at）+ 14 端点 + `/api/strategies` 列表详情 `library` 字段；
`StrategyPoolApiFlowTest` 7 项覆盖。迁移链省略（本仓无 ui_prefs 影子面与 v1 文件，
空池起步，降级由前端 maybeUploadLegacy 经 only_if_empty 上载闭环）。

### 6. 矩阵特征支持注册因子

`factor_rank_research` 的 scoring 因子此前只认约 25 个硬编码内置列名，用户
uf_/cf_ 因子直接 `unsupported factor`——上游给 `matrix_feature()` 加了注册因子
分支。回移：新增 `RegisteredFactorFeatures`（窗口集反构 FactorMatrix → 物化 →
取末根）、策略双路 feature 解析（注册因子走物化、内置列走窗口访问器）、
`ScreenerBeansConfig` 注入共享 FactorRegistry；`RegisteredFactorScoringTest` 5 项
（含「自定义因子与等价内置列同分」的口径一致性实证）。

### 7. 信号保存的 created_at / archived 治理

上一轮把这条判成「本仓契约体透传、无缺省静默翻转面」并登记为遗留 P1——复核后
是**误判**。本仓 `save` 纯 Map 透传，但 vendor `AddFactorSignalDialog` 用固定 id
（`f_{factor_name}`）做 upsert，载荷只带 id/name/kind/enabled/conditions：

- 对已归档信号再从因子行「存为信号」→ 载荷无 `archived` → 盘上归档位整体丢弃，
  信号从档案库**静默复活**（用户可见的语义错误）
- 旧定义永远没有 `created_at` → 列表按该键倒序，新信号沉到末尾

回移（对齐上游 `save_signal`）：`save` 先读盘上现有定义，`archived` 取「显式携带值
?? 原值」（None 保留，绝不被缺省载荷翻转），归档写/沿用 `archived_at`、恢复置 null；
`created_at` 取「载荷值 ?? 盘上值 ?? 补写」；`setArchived` 同步为旧定义补写创建时间。
`ParitySweepFlowTest` 增 `customSignalSaveGovernsCreatedAtAndArchived`（6 段断言）。

## 遗留（P1 待排期，非漂移）

- 策略池备份恢复面（上游 `restore_snapshot` 在 `config_backup` 子系统内；本仓备份
  子系统整体未移植，恢复面随之一并排期）
- **存量 LIVE 端点缺口 48 条**（`docs/upstream/unported-endpoints.md` 生成物）。
  口径修正与补完的过程：52 →（三处漏报暴露）150 →（本轮补完）48。
  判定记录见 `docs/settings-prefs-extdata-backport.md`。
  - **模拟盘 15**：未规划子系统（上游 1212 行资金记账域：T+1 可卖、涨跌停拒单/
    排队顺延、除权调整、append-only fills 台账重放、自动跟单、多账户隔离、arena
    批量）。不是漏补的端点，是 `INTEGRATION-PLAN.md` M0–M10 里没有的阶段。
  - **策略守护 8**：批量回测编排 + 观察/退役周期状态机 + 实验室报告，同样未规划。
  - 其余零散：regime 5（无数据面，ADR-0007）、挖掘锁 3、数据完整性 3（需 20 字段
    巡检报告，本仓只有 5 字段指标快照）、RPS 2、复盘 2、其余单点
- 2026-11-12 已回移 AI 助手六端点 + AI 连通性测试（当时口径 64→52），详见
  `docs/m10b-assistant-deviations.md`

## 验证

- vendored 前端 `tsc --noEmit` 绿（冲突合流后）
- domain 因子面 73/73；WatchlistApiFlowTest 14/14；FactorPlatformApiFlowTest 13/13；
  ParitySweepFlowTest 7/7（含新增治理用例）；全 reactor 结果见 CI
