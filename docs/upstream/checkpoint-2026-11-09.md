# 上游 checkpoint 2026-11-09（TSP 大版本同步）

> 距上次同步 2026-09-13 近两个月，tick-stock-panel 积累 **1299 commits**（v0.3.25→v0.3.34+）。
> 本 checkpoint 为执行记录（subtree pull 已完成），详见 `upstream-lock.yaml` 前滚注记。

## 决议

| 上游 | 基线→新头 | 决议 |
|---|---|---|
| tick-stock-panel | cf137e01d→b8303417f | **subtree pull 执行**（1299 commits；我方 41 处 subtree 直改中 24 个 custom/ 插槽 0 碰撞、9 文件交集 4 真冲突全部合流）；vendor pnpm install + tsc + vite build 全绿 |
| financial-api | 402574a6→0a629aba2（docs@2026-09-15.1） | **pin 前滚 + 权威源迁移**：GitHub 仓库停止维护（404），用户指认权威文档源迁移至在线站 https://fuyao.aicubes.cn/docs/（Docusaurus + /llms.txt + /llms-full.txt 机器可读全量聚合）；全量快照落库 docs/upstream/financial-api-llms-full-2026-11-09.txt（554KB）；在线版消费面逐项核对**零漂移**（prices 快照/历史K字段、financials-indicators abilities 面、涨停四族 seal_money/continue_day_cnt、auction stage 枚举、基金四端点路径） |
| vibe-trading / daily_stock_analysis / cola / agentscope-java | 无漂移 | 保持（VT 未挂载、DSA 已退役、cola 跟使用者分支、agentscope 2.0.3 月度节奏未到） |

## TSP 升级要点（1299 commits 主要面）

- **统一图表引擎**（706b26df1 等）：个股分析/指数页图表引擎归一，ECharts 分时/回测交易回放
- **分钟策略全链**（a0cbbd0c1、2d28703ed）：可导入分钟量价策略 + AI 生成/执行贯通（本仓 Java 未移植分钟面，惰性）
- **策略去内置化**：`strategy/builtin/` 注册面移除 → `strategy/seeds/` 升级迁移面（主进程 lifespan 一次性补种老用户）；**worker 策略面只扫 data_dir/strategies/{custom,ai,composite}**（Java StrategyRegistry 面与 worker 集成见下「三集成修复」）
- **挖掘 runtime v3**（mining-v3/algorithm、factor_v2/methodology、champion weights 精炼、mining lock admin 339 行）
- **设置页面板重构**：菜单设置/扩展页归拢进「页面管理」（legacy 深链兼容），新增 ApiTokens/ImportCenter/Definitions/PageAdmin/About 五 tab，面板 lazy 化
- **ext-data 单表配置导入导出**（不含密钥）、插件管理面强化、fuyao 批量历史日K与旧接口回退

## 我方冲突合流（4 真冲突，9 交集文件）

| 文件 | 解法 |
|---|---|
| StockPreviewDialog.tsx | 上游重构为懒加载壳（内容迁 StockPreviewDialogContent.tsx）——壳取上游；自选分组多选 Picker hunk 重施加至新内容文件（import/groups query/JSX 三处） |
| Settings.tsx | 上游 lazy 面板结构取上游；补回登出卡依赖 import（LogOut/useMutation/api/usePreferences）；PageHeader 双 prop（上游 className + 我方 right=AccountLogoutCard） |
| Watchlist.tsx | 上游行合并缓存（mergedRowsCacheRef）取上游；缓存键扩 pos 字段容纳我方 position_flag（缓存失效语义保持） |
| MenuSettings.tsx | 上游同款扩展导航实现为超集（+removedNs 物理删除过滤+extensionId+navOrder 默认序）取上游；保留我方徽标样式（pill 高亮） |

5 个自动合并文件（index.html 小屏跳转、vite /m 代理、api.ts timeoutMs、DataSources chipCaps、MiningWorkbench）hunk 全存活（grep 实证）。

## worker 三集成修复（scripts/sidecar/mining_worker.py，vendored 零修改纪律不变）

1. **混合分区扫描**（9/15 已修）：consecutive_limit_ups/downs 目标 Int64 + integer_cast=upcast（上游 UINT_32 注解分区 × Java INT32 分区混存；parquet.py 本次零变更，补丁原样适用）
2. **anyio 同步导入桩**（新）：上游 `ext_data.py` 模块导入期构造 `anyio.CapacityLimiter(1)`（async-only 对象）——FastAPI 主进程在事件循环内无事、纯同步 worker 进程 `AsyncLibraryNotFoundError`。启动面把 `anyio.CapacityLimiter` 包为上下文分流惰性代理（事件循环内原装/同步上下文线程锁桩）；limiter 仅 async 面消费，worker 永不触及。锚：`scripts/dev/test-mining-extdata-import-compat.py`
3. **策略目录面**（新）：`_strategy_dirs` 对齐上游（builtin→research；builtin 兼容转发壳被策略安全扫描拒绝，引擎缺 factor_rank_research 致 `_prepare_base_market` 炸）

测试夹具按新契约补种：`testsupport/MiningStrategySeed.seedGoldenCross`（三真 worker 测试共用——上游去内置化后 DATA_DIR/strategies/custom 必须有策略文件）；MiningApiFlowTest 夹具扩 8 标的强动量梯度（新筛选链下 2 标的截面 0 达标）。

回归：MiningApiFlowTest 5/5 + sidecar 三件套 7/2/1 + FactorPlatformApiFlowTest 12/12；生产 DATA_DIR 手工信封 worker 全链 `succeeded`（mining-v3，1 候选）。已知偶发：worker 退出阶段 0xC0000005（Windows 原生线程竞态，worker.py 文档在案，终态已完整不丢结果）。

## port-trace 前滚策略

- financial-api 7 条 → 0a629aba2（消费面零变更，安全前滚）
- TSP 79 条 baseline **保持升级前锚**——stale 信号有意保留，回移植复查归后续逐条工单（重点：mining runtime v3 / 策略去内置化 / minute 流式化 / 矩阵缓存）

## 遗留工单（候选）

1. TSP 79 条 port-trace 回移植复查（stale 面）
2. 生产面手动挖掘选策略时 worker 端需 DATA_DIR 有策略文件——Java 启动补种（对齐上游 seed_missing_builtins 语义）或 UI 提示，评估后定
3. 上游新五设置 tab（ApiTokens/ImportCenter/Definitions/PageAdmin/About）Java 端点面零移植——UI 可进但功能 404/空形，按用户反馈择要移植
