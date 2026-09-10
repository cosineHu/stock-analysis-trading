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
