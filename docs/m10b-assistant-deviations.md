# M10b AI 对话助手 — Deviations（实现偏差与决策记录）

> 2026-11-12 · 回移 TSP `app/custom/assistant/` 六端点。
> 上游对应面见 `docs/upstream/unported-endpoints.md`（本文落地后该 5 条 LIVE 已消除）。

## 为什么做这个而不是模拟盘

两者都是 `unported-endpoints.md` 里的 LIVE 缺口（有页面真调用、点了 404），取舍依据是**正确性风险**：

- **助手**：工具面以只读查询为主，复用本仓已有 Exe；错答可以被用户当场核对（数字来自工具返回）。
- **模拟盘**：上游 `strategy/paper.py` 1212 行资金记账域（T+1 可卖、涨跌停拒单/排队顺延、除权
  调整持仓与成本、fills.jsonl append-only 台账重放、自动跟单规则、多账户隔离、arena 批量）。
  **做半对比不做更糟**——错的盈亏比没有盈亏比。

模拟盘不是「漏补的端点」，是**未规划子系统**（`INTEGRATION-PLAN.md` M0–M10 无此阶段）。
纳入路线图属产品决策 + 新里程碑，不在本轮回移范围。

## 一、工具面 14 / 上游 22

只做**已有 app 层 Exe 可薄封装**的工具，不新建 infra 客户端方法：

| 已实现（13） | 复用的 app 层 Exe |
|---|---|
| `get_stock_quote` | `SnapshotCache`（轮询池内直读）/ `SnapshotFetchExe`（池外即时取） |
| `get_stock_daily` | `KlineDailyQryExe.query` |
| `get_market_overview` | `OverviewQryExe.marketOverview` |
| `get_indices` | `IndexQuoteQryExe.quotes` |
| `get_watchlist` | `WatchlistQuoteQryExe.quotes` |
| `get_abnormal` | `AbnormalViewExe.overview/intraday` |
| `get_lots` | `LotExe.list` |
| `run_strategy` | `ScreenerRunExe.runPreset` |
| `get_factor_values` | `FactorPanelLoader.loadFullHistory` + `FactorMatrix.column` |
| `check_data_coverage` | `DataStatusQryExe.status` + `FactorPanelLoader.latestDate` |
| `add_to_watchlist`（写） | `WatchlistExe.addBatch` |
| `create_signal_strategy`（写） | 直接写 `user_data/custom_signals/{userId}/{id}.json`（与 `CustomSignalTspController` 同布局） |
| `sync_data`（写） | `PipelineJobRunner.run` |

**未实现（上游有、本仓无 app 层数据面）——M58（2026-11-21）按现状重对账**：

自本清单初稿（2026-11-12）后，多处数据面已落地并先后迁入工具面（regime 族 M11-P4、
分析框架 M12-P1、研究档案 M12-P2.6、回测历史 M15、信号统计 M16；**板块轮动/个股关键
价位/信号库列表/数据任务进度 M58**——`get_sector_rotation`/`get_stock_analysis`/
`list_signals`/`get_sync_status` 四个转正，附 `list_signals` 存储直读与空态如实单测，
suggests 的「板块轮动」引导语同步转正）。

**仍未实现的剩余缺口（4）**：
`get_financials`（财务四表——`StockDetailQryExe.finance` 是 private 且只覆盖指标 + 利润表摘要；
资产负债表/现金流量表连 `FuyaoClient` 都无方法）、`create_strategy`（adapter 全部 400 占位——
完整 Python 策略生成本仓 fail-closed 不接）、因子排名 Top N（只有 `FactorMatrix` 积木）、
`list_ext_tables` / `query_ext_table`（过滤/排序/日期逻辑绑在 adapter 的 ExtDataTspController，
复用需 app 层重构——留独立票）。

另：本仓**不实现** `get_stock_analysis` 的上游 latest 行回传（levels 摘要与 close 已覆盖，
series 时间序列对模型无用省略——上游 _get_sector_rotation 省矩阵同思路）。

**没有 `run_backtest`**：`BacktestRequests.StrategyParams` 27 个字段，让模型填全套参数风险过高
（填错就是一次真实算力消耗 + 一份错结果）。留下 `run_strategy`（选股）已覆盖「帮我筛一下」的主场景。

作工具面裁剪的直接后果是 `suggests` 只列已实现方向（`AssistantToolCatalog.SUGGESTS`）——
引导用户问出「本部署不支持」比不提供该引导更糟，有单测锁这条纪律。

## 二、不用 `ReActAgent`（M6 研究 Agent 用的那个）

两个硬理由：

1. **事件对不上**：`ReActAgent.streamEvents` 产出 31 类 UPPER_SNAKE 事件
   （`TextBlockDeltaEvent` 等），而前端助手协议是 `{type:"delta",content:"..."}`。
   用它等于在中间再插一层映射，且中间状态（多段 text block 的边界）不可控。
2. **确认闸门语义不够**：上游要「拒绝 / 超时 / 批准」**三态分开回填**给模型——
   把「超时没人点」说成「用户拒绝」会让模型误以为用户明确反对该操作。
   agentscope 的 `RequireUserConfirmEvent` 只有两态，而 `PermissionGate` 是
   `ReActAgent$CallExecution` 里的 **private record，外部不可注入**。

直接用 `Model.stream(messages, tools, options)` 走循环：事件语义完全对齐前端，闸门自己实现。

## 三、NDJSON 用 `ResponseBodyEmitter(0L)`，不用 `SseBufferPump`

`SseBufferPump`（SSE 端点共用）是「内存缓冲 + 200ms 轮询 + 游标回放」模型，三个不适配点：

1. 首字延迟被 `pollMillis` 量化（≥200ms），对话要逐字；
2. 事件先堆内存环形缓冲；
3. 其注释明确「泵中断任务继续」——客户端断连后生成不会停（上游 `chat_service`
   是 `task.cancel()`）。

改用 `ResponseBodyEmitter`：每 fragment 显式 mediaType 后由 MVC 自动 flush；
`onCompletion/onTimeout/onError` 取消生成任务与心跳线程。

**`0L` 必写**：本仓未配 `spring.mvc.async.request-timeout`，`WebMvcAutoConfiguration`
只在属性非 null 时设默认超时，不设即回落 Tomcat 30 秒 → 长对话被中途掐断。

**`X-Accel-Buffering: no`**：本仓现有 SSE 端点都没设（grep 0 命中），前面若有 nginx
会缓冲整个响应，对话变成「憋到最后一次性出现」。上游 `routes.py` 显式设了，照抄。

## 四、不接 Codex CLI provider

上游 `chat_service` 按 `is_codex_cli_provider()` 分派到 `stream_codex_round`（子进程 CLI +
结构化输出适配）。本仓 `provider` 恒报 `openai_compat`：只接 OpenAI 兼容 HTTP 端点
（`ModelFactory` 三变量），无 Codex CLI 子系统。前端有 `provider` 字段但只用于展示与
「不支持工具」文案，不影响功能。

## 五、工具结果回传 `charts`（M56 已补，2026-11-21）

前端 `AssistantChart` 支持 `daily_kline` / `intraday` 两种图（`tool_result.charts`）。
初版本仓不产出该字段（留作后续增强）——M56 回移上游 tools.py 双 payload 后本节原
「暂无」已失效，现状：

- `get_stock_daily` ≥2 根附 `daily_kline`（封顶 120，[date,o,h,l,c,v]，volume 缺失 null 保留）；
- `get_stock_quote` 单标的附 `intraday`（封顶 240，[HH:mm,close,volume]，volume 缺失
  0.0 图元占位——上游同式；prev_close 取快照昨收，分时会话 prevClose M1 恒 null 不作基准）；
- 本地无分时/查询失败不附不阻断（上游 try/except 同语义）；
- 消费面：vendor 助手自动渲染；**移动端助手页仍仅足迹卡无图渲染面**（键被安全忽略），
  移动端出图留独立票。

## 六、顺带补的 `POST /api/settings/ai/test`

设置页「测试」按钮（AI 连接）此前也是 LIVE 缺口。上游语义是**草稿连通性探测**——
用表单值直接建临时客户端发一条最小请求，不碰任何持久化状态（上游注释记录的动机：
旧实现先保存再测试，测试失败时坏配置已落盘并被状态栏展示为已连接）。

本仓有个额外张力：AI 配置是 env 驱动、界面覆写明确 400。所以这里做了两件事：

1. **照测表单值**（缺则回落 env，与上游 `req.api_key or secrets_store.get_ai_key()` 同口径）
   ——用户在表单里改了地址/模型，至少能验证「这些值能不能连通」；
2. **响应带 `applied=false` + `note`** 明说「测试仅验证连通性，保存改动不会生效」。

第 2 点是必须的：不写这句，用户点完测试看到「连通成功」会以为配置改好了，实际
下次调用仍走 `.env`。这是「说了做不到」类错误，有 FlowTest 断言锁住。

实现落在 `app/ai/executor/AiProbeExe`（自建 `WebClient`，与 `LlmTestExe` 同做法——
容器里没有 `WebClient.Builder` bean，注入它会拉起整个上下文失败）。
`api_key` 只进 Authorization 头，错误片段脱敏后最多 200 字，FlowTest 断言
响应里不含测试用的 key。

## 验证面

- app 层单测：`AssistantEventsTest` 10（snake_case 逐键）/ `PendingActionsTest` 9（三态 +
  容量 + 清扫）/ `AssistantSessionStoreTest` 9（camelCase 往返 + 裁剪 + 损坏降级）/
  `AssistantToolCatalogTest` 16（写工具必挂确认卡、suggests 不指向未移植能力、schema 与分派
  一一对应、历史截断、UTF-8 截断）/ `AiProbeExeTest` 6（缺参 fail-closed、表单优先回落 env、
  每条结果必带 applied=false + note）
- FlowTest：`AssistantApiFlowTest` 12（六端点在位、camelCase 往返、未知 decision 404、
  未配置 AI 时 NDJSON error→done、用户隔离、未登录 401、wire 无 SSE 帧头）；
  `ParitySweepFlowTest.aiSettingsProbeIsHonestAndDoesNotPersist`（探测不落库、
  不可达地址走 ok=false 不抛 500、api_key 不回显）
- 全 reactor 见 CI

## 生态位说明

上游把助手做成「L2 二开模块」——`backend/app/extensions` 注册、`frontend/src/custom/*`
自动发现、删目录即卸载。本仓是单体 Spring Boot，无等价扩展机制：`AssistantTspController`
是普通 `@RestController`，参与正常装配与鉴权（`anyRequest().authenticated()`）。
语义上保持「自包含」：不修改 `WebSecurityConfig`、不新增全局配置项、不改任何既有 controller。
