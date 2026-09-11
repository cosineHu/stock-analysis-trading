# ADR-0009: 工作台端点返回风格与 adapter←infra 豁免边界

Status: Accepted
Date: 2026-09-11
Partially supersedes: ADR-0006（决策三的"工作台/移动端新端点返回 COLA Response 统一结构"）

## Context

架构巡检（/improve-codebase-architecture，2026-09-11 候选 C3）发现两个相关漂移：

1. **返回风格**：ADR-0006 判词"工作台/移动端新端点返回 COLA Response 统一结构"，但 M6–M8 新端点族（research/events/heatmap/upstream）全部手拼 LinkedHashMap 裸投影，唯一守约的是 settings/notify 面（PushController 等）。移动端 `client.ts` 实为**双兼容**（COLA 信封解包 + 裸投影直通），两风格对其均透明。
2. **分层穿透**：adapter 直接 import infrastructure 存储类型 16 处——TSP 兼容端点（契约镜像面，M3 起惯例）与 workbench 新代码（M6–M8）混在一起；后者使 app 的 seam 被持久化行类型定义，替换存储实现（ADR-0004 预留 SQLite profile）时 web 层被牵动。

## Decision

1. **返回风格二分合法化**（修订 ADR-0006 决策三）：
   - **COLA SingleResponse 信封**：需要 COLA 错误码信封语义的域——auth/notify/settings（既有形态不变）；
   - **裸投影（Map/record 直出）**：TSP 契约镜像端点（ADR-0006 第一条既有裁决）与 workbench 查询/流式端点（契约以 api-contract + `client.ts` 双兼容为准；SSE 端点天然裸流）。
   - 新端点族选型时在 javadoc 注明所属风格；不作为缺陷修复对象。
2. **adapter←infra 豁免边界**：
   - **豁免**：TSP 兼容端点的契约镜像 import（AuthTsp/IntradayTsp/SystemTsp/MiningTsp/ReportTsp/TspInstrumentCatalog——上游契约即 infra 行形状，镜像而非穿透）；config 类（RealtimeProperties 等，非存储）；M2–M4 遗留 workbench 四处（AdminDataSource/Quality/Market/Pipeline——登记为 opportunistic 治理，触碰时顺手收敛，不专项）。
   - **禁止新增**：workbench 新端点族不得新增 infra import——投影 record 与组装逻辑归 app 层（2026-09-11 已治理 research 两文件 + event 一文件：SessionSummary/MessageView/SessionDetail、EventView/AnalysisJson/AnalysisJson 化的 AnalysisDone 均为 app 自有视图，wire 逐字节不变，FlowTest 13/13 回归绿）。

## Consequences

- 两风格并存成为合法现状；阅读者以控制器所在包 + javadoc 判断契约风格，不再视为待修缺陷。
- workbench 新代码的 infra import 在 code review 时即时拦截；存量 4 处不排期。
- C3 巡检候选就此关闭（治理部分随本 ADR 落地，其余记档豁免）。
