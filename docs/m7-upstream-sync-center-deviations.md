# M7 上游同步中心 — Deviations（偏差与决策记录）

> 2026-09-10 · M7 三票收口。规格基线 `.scratch/m7-upstream-sync-center/spec.md`（Q1–Q6 主线按推荐默认锁定）。

## A. web 端只读 git 决策（spec Q1）

后端只执行**只读白名单** git 命令（`ProcessGitRunner`：`ls-remote`/`rev-list --count`，参数白名单校验不经 shell、单命令 5s 超时 destroyForcibly）；**不做 fetch/同步动作**——那会改写工作树与 remote-tracking 引用，归 `scripts/upstream-sync --fetch` 与每周 upstream-check Action。Tier B behind_count 消费已 fetch 的 `tsp/main` ref，未 fetch 时如实 null（前端提示跑本地脚本）。

## B. 降级面语义（spec Q3/Q6）

纯只读查询面**无 4xx 语义**：docs-dir 缺失/解析失败/全部上游离线 → HTTP 200 + `degraded=true` + note（含「可在本机执行 scripts/upstream-sync --fetch」指引）；单上游 git 失败只降该家 `state=unknown` 不影响其余。`app.upstream.docs-dir` 缺省 `../docs/upstream`（后端 dev cwd=backend/）——**从其他目录启动 jar 会触发降级面**（属设计行为，非故障）。

## C. Tier C live diff 未做（spec Q2）

port-trace 仅静态面（条目 + status/milestone）；live diff 的 P0/P1/P2 数据口径分级需 `git fetch`（侵入工作树），留独立小票（config 开关预留）。前端指引本地跑脚本获取实时分级。

## D. JSON 键名映射

聚合 record（`SourceView`/`TraceView`）经 Jackson3 序列化——record accessor 名为 camelCase，契约 snake_case 键（`upstream_head`/`latest_tag`/`behind_count`/`java_class`）以 `@JsonProperty` 显式映射（FlowTest 实测：无注解时 Jackson3 输出 camelCase 偏离契约）。顶层响应由控制器 Map 手拼（天然 snake）。

## E. 真实漂移检测留证（2026-09-10）

上线即检出真实漂移：tick-stock-panel subtree **behind_count=55**；agentscope-java 最新 tag **2.0.3 ≠ 锁定 2.0.2**（behind，随行 latest_tag）；vibe-trading/daily_stock_analysis pinned 均落后上游 HEAD。`/ai/ping`/研究 Agent 所用的 BOM 2.0.2 仍按 lock 稳定（升级动作由 checkpoint 例行评估，不因可视化面自动触发）。

## F. 验证面

- app：`UpstreamCheckpointQryExeTest` 7 例（FakeGit 关键字路由响应表：synced/behind/unknown 三态、agentscope tag 比较、tsp rev-list、TTL 缓存命中计数断言、refresh 失效、全 unknown degraded、lock 缺失 degraded）；
- start：`UpstreamApiFlowTest` 4 例（@Primary FakeGit hermetic + @TempDir fixture：401/契约形状/refresh/删 lock 文件后 degraded 面）；
- `node scripts/dev/e2e-upstream.mjs` 对真实后端 PASS（含真实漂移数据）；
- 前端 tsc 零错误（子代理 + 主线双验）+ 浏览器点亮截图。
