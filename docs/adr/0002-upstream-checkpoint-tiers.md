# ADR-0002: 六上游 checkpoint 机制（Tier A/B/C）

Status: Accepted
Date: 2026-09-06

## Context

工程基于六个开源上游构建：tick-stock-panel（最高优先级参考，前端直接 vendor 并持续本地修改）、Vibe-Trading 与 daily_stock_analysis（过渡期 sidecar）、agentscope-java 与 COLA（构建期框架）、Financial-API（文档契约快照）。上游均活跃迭代（TSP 日均 ~9 commits），必须能持续跟进、合并并追溯每一次移植，否则集成将随时间腐化。

## Decision

三级机制，覆盖全部六个上游：

- **Tier A 制品级固定**：`docs/upstream/upstream-lock.yaml` 分 `sidecars`（运行时容器，pinned_commit）与 `frameworks`（构建期依赖，BOM 版本 + 冒烟项 + 跟进节奏）两节。升级流程统一为：fetch → 比对 checkpoint 以来变更 → 更新 lock → 升级 → 冒烟（agentscope 需编译级验证；COLA 需重 install）。
- **Tier B git subtree vendor**：TSP 以 `git subtree add --squash` 引入 `external/tick-stock-panel`，每个 checkpoint `subtree pull --squash`。选 subtree 而非 submodule：vendor 前端要持续本地修改，需要真 merge 语义。
- **Tier C 移植追溯**：`docs/upstream/port-trace.yaml` 登记 Java 类 ↔ 上游源文件 + 基线 commit；`scripts/upstream-sync` 对每条 trace 计算基线到上游 HEAD 的 diff，产出 P0（数据口径）/P1（功能新增）/P2（重构）分级待回移植清单；GitHub Action 每周一自动执行并开 issue。

## Consequences

- 仓库承载 vendored 树，checkout 体积增大；CI 不把 external/ 视为本工程代码（仅作契约探测器输入）。
- 数据口径类上游变更（涨跌停/限速/交易日探针/PIT 财务）为 P0，必须优先回移植。
- vendored 前端在 PR 上跑 tsc 作为接口契约破损探测器。
- 后续新增上游必须先登记 lock 再引入代码。
