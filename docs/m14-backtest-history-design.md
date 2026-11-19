# M14 设计纪要：回测的存续与随身（Backtest Runs Persist & Travel）——验证一节

> 状态：设计稿（2026-11-19 起草）。前置事实：M13 四票 + 偏差收口全闭环，
> 研究闭环三节（判断 M11 → 留存 M12 → 对账 M13）完整；未移植端点基线
> **0 LIVE**（缺口清零）；全 reactor 回归绿（439/440，唯一失败=午夜 flaky
> 已定性留票）。本文回答：**研究闭环之后，下一个用户可感知的断点在哪**。

## 一、断点诊断（数据面实证）

| # | 断点 | 证据（2026-11-19 实测/在册） | 对应理念 |
|---|---|---|---|
| 1 | **回测结果 5 分钟即逝**：`BacktestJobRegistry` 内存态不落盘（注释自证「一次性回测结果不落盘，TSP 同语义」——移植忠实上游非缺陷，但本仓已是多端工作台，重启即全丢），TTL 300s + 完成留存上限 16 条 | `BacktestJobRegistry.java:35,54,59`（TTL_MILLIS=300_000 / MAX_FINISHED_JOBS=16）；无任何 backtest_runs 表（迁移至 V39 止） | VT：验证记录与研究档案同权——判断都版本化存档了，检验结果却蒸发 |
| 2 | **回测无历史面**：没有「跑过哪些」列表端点（仅 mining sidecar 有 `/backtest/mining/runs`）；想对比上周和今天两次同参数回测的差异只能凭记忆 | `BacktestTspController` 端点清单：status/run/stream/evidence/cancel/optimize/walkforward——零 history 端点 | 对账（M13-P2）的回测版：跑过什么、当时指标是什么，应可查 |
| 3 | **移动端回测完全不可见**：33 页零 `/api/backtest/strategy/*` 调用（LabPage 只看 mining 战报）；桌面能跑能看，手机连结果都看不到 | mobile src 全局 grep 无 strategy/run 调用；SignalsPage 已有自定义信号（`/api/custom-signals`）、策略清单源在册（`/api/analysis-strategies`） | 移动面是主战场（M12/M13 判断延续）：验证能力应随身 |
| 4 | **午夜 flaky（昨日留票）**：`PipelineFlowTest.nonForcedTriggerIsSkippedByIdempotencyKey` 幂等键含 `LocalDate.now(clock)` 真实时钟，跨午夜跑必红 | 11-19 00:0x 全 reactor 439/440 唯一红；同代码白天 440/440 + 凌晨单类重跑 6/6 绿（三重证据）；产品侧 `clock` 已是注入字段（`PipelineJobRunner.java:94`） | 工程健康：CI 若在午夜窗口跑必红，属真实测试缺陷 |

**公理续集**：M13 收束了研究闭环的时间轴。下一节是**验证**——「判断 → 留存 →
对账」之后，想法应该能**放回历史里检验**，且检验结果**不随重启蒸发、不困在
桌面**。M14 交付「**验证可存续 + 验证可随身**」。

## 二、M14 设计：四票

### P1 回测运行留痕（V40 表 + 写路径；纯后端）

1. **`V40__backtest_runs.sql`**：`backtest_runs` 表——
   `id` PK、`run_key`（registry job key 同域）、`user_id`、
   `request_json`（canonical 参数，可复现）、`strategy_ids`/`start_date`/
   `end_date`（拆列供列表过滤）、`status`（SUCCEEDED/FAILED/CANCELLED
   如实）、`error_summary`、`duration_ms`、`metrics_json`（SimStats
   结构化摘录 + trades 计数）、`data_revisions_json`（创建时日K世代戳）、
   `created_at`
2. **写路径**：任务终态处落一行（成功/失败/取消都入史——CANCELLED 如实
   入史不伪装）；`detail 明细不落`（equity/trades 曲线体积大且参数可复现
   ——「摘要入史、明细重跑」为界）
3. **世代诚实**：换届时不删不改历史，详情读时对账当前世代 → 标
   `data_stale`（「指标为当时数据口径」如实呈现，与 registry 换代作废
   语义对偶但历史不追溯作废）
4. **有界历史**：每用户保留最近 50 条，超出删最旧（append-only 精神与
   无限膨胀的折中）

### P2 历史 runs 端点（读面 + 契约）

1. `GET /api/backtest/runs?limit=&status=` → 本人 runs 倒序（跨用户不
   可见——与 registry 的 user 维度门禁同哲学，他人 run「查无此条」）
2. `GET /api/backtest/runs/{runKey}` → 单条详情（request + metrics +
   data_stale + 免责行）
3. snake_case 契约（`run_key`/`strategy_ids`/`error_summary`/
   `duration_ms`/`data_stale`——HTTP 契约键纪律，FlowTest 逐键断言）

### P3 移动端回测页（BacktestPage；纯前端 + P2 端点消费）

1. **发起卡**：策略选择（`/api/analysis-strategies` +
   `/api/custom-signals` 双源合并）+ 因子可选 + 区间（缺省 end−180）→
   POST `/strategy/run` → 结果视图（SSE 复用现有 openEvents 基建，
   断线重连同参命中语义已有）
2. **历史列表**：P2 端点逐行（策略/区间/状态徽章/总收益/最大回撤/夏普）
   ——与 M13 日报列表行同构
3. **详情视图**：SimStats 指标网格（LabPage 战报样式基因）+ `data_stale`
   如实提示 + 页脚固定「历史模拟不构成投资建议」；`benchmark_curve`
   恒空如实显示「基准未提供」（诚实边界维持）

### P4 午夜 flaky 修复（工程健康小票；独立）

start 测试装配注入 `Clock.fixed(...)`（产品侧可测设计已就位，成本极低），
PipelineFlowTest 对午夜免疫；顺带审视同类真实时钟日界断言的测试。

## 三、验收表

| 票 | 验收（全部 GUI 活体 + API 终态双证） |
|---|---|
| P1 | 跑一次真回测 → `backtest_runs` 一行 SUCCEEDED（metrics 与 SimStats 逐值核对）；取消/失败路径各入史一行如实；重启后端 → 行仍在；第 51 条触发淘汰最旧 |
| P2 | runs 列表本人可见倒序；详情逐键 snake_case；他人 run_key → 404 如实；换日后详情 `data_stale=true` |
| P3 | 移动端发起→流式→结果卡全链活体；历史列表/详情数值与 API 一致；免责行在位；基准空如实 |
| P4 | `PipelineFlowTest` 固定钟装配后绿；同法跨午夜重跑仍绿 |
| 回归 | 全 reactor 绿；双真实编译门；不触发 CI（额度恢复后统一补跑，既定决定） |

## 四、明确不做（红线与边界）

- **不做策略绩效评分/排行/推荐**：回测结果是历史事实，好坏解读留用户
  ——荐股红线推论（与 M13「不评对错」同根）
- **不做 equity/trades 明细全量落库**：体积与可复现性的折中——摘要入史
  为界（detail 重跑即得，参数在 request_json）
- **optimize-robust / walkforward 不入史**：首期 strategy 面（消费面最
  大）；二期视移动端消费再定
- **不动桌面 vendored 前端**：M13 判断延续，移动面是主战场
- **benchmark_curve 恒空 / factor_attribution 恒 null 边界维持**：
  不造假填充（诚实边界是资产不是债）

## 五、落位与依赖

- P1 → P2 → P3 依赖链（表 → 端点 → 页面）；P4 完全独立可先行/垫后
- P1 触点：新迁移 + registry 终态回调处一行写入（低侵入）；
  P2 触点：BacktestTspController 两端点 + 契约文档；
  P3 触点：mobile 新页 + api 模块（SSE/列表/详情三接口薄封装）
- 无新外部依赖；唯一新表 V40；风险中低档（写路径在终态回调，不碰引擎循环）
