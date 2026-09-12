# 上游 checkpoint 2026-09-11（M8 收尾例行）

> 依据 `scripts/upstream-sync --fetch` 全量报告（Tier A/B 六上游 + Tier C 移植追溯）。
> 决议原则：低风险先做（agentscope BOM），侵入面大的（subtree pull / P0 回移植）立票缓办。

## 决议

| 上游 | 检测 | 决议 |
|---|---|---|
| agentscope-java | 最新 tag 2.0.3 ≠ 锁定 2.0.2 | **本次升级**：BOM 2.0.2→2.0.3（46 修复面 API 零破坏）。注：#2796 schema 并发锁仍在 main 未入 2.0.3——app 层 schema 预热模式（ExpertAnalyst/EventAnalysisExe）保留不删 |
| tick-stock-panel subtree | 落后 109 commits | **立票缓办**（见 issues/）：subtree pull 会带入 vendor 前端 diff + P0 指标口径回移植，需独立对拍 |
| financial-api | docs 契约快照落后，FuyaoClient P0×2 | **立票缓办**（见 issues/）：逐字段核对 FuyaoClient 条目 |
| vibe-trading | pinned 5c2766f9 | 保持（VT 未挂载，M8 评估维持） |
| daily_stock_analysis | pinned 303f4e1c | 保持（DSA 已退役 ADR-0008） |
| cola | 使用者分支 cfe7f74b | 保持（Central 5.0.0 不适用 SB4；升级需重 install 组件，无驱动） |

## Tier C P0 清单（数据口径——回移植前跑对拍）

- TSP 指标计算器 ×3：TrendBasicIndicatorCalculator / OscillatorVolatilityIndicatorCalculator / LimitStreakCalculator（各 1 文件变更）
- financial-api → FuyaoClient：2 文件（字段/端点口径待逐字段核对）
- P2（EnrichedRow/StrategyRegistry/StrategyParams 各 1 文件）：按需批量处理

## 遗留工单

见 `.scratch/upstream-checkpoint-2026-09-11/issues/`（01 TSP subtree pull 评估 + P0 指标口径回移植对拍；02 FuyaoClient 契约核对）。

## 增量复查 2026-09-12（次日例行，非新 checkpoint）

两票已于 2026-09-11 收口（01→e4fcf8f31、02→ec1860caa），本轮对 fetch 后的最新上游头复查漂移并处置：

| 上游 | 基线→新头 | 漂移 | 处置 |
|---|---|---|---|
| tick-stock-panel | a90c12b3a→54ef03ac7 | 2 commits（mining 环境补算弹窗 + settings full_minute 字段），traced 指标面零变更 | **subtree pull 执行**（3 文件不触 custom/ 插槽；vendor tsc 绿）；弹窗对本仓惰性（require_regime:false 固定 + /api/regime/recompute 未镜像——如启用 T-1 fail-closed 校验需补该端点，记候选）；full_minute 字段 Java SystemTspController 已镜像 |
| financial-api | 44b7aa34→402574a62 | 快照 2026.09.11.1：消费面三端点（fund profile/nav/snapshot）零变更；ETF 历史日线标注固定前复权；新增 fund 回测×2/指标×2/QDII×2 与衍生品域 17 能力 | **零回移植**，仅记录；Fuyao*/Fund 回归绿（FundQryExe 9 + FuyaoFund WireMock 8 + 全家族）；fund_type 消歧正道（meta tickers/search asset_type）枚举扩 futures/options 不影响既有用法 |

lock/trace 双前滚：tsp 67 条→54ef03ac7、financial 7 条→402574a62（docs@2026-09-11.1）。
