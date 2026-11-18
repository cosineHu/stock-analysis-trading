# M12 设计纪要：策略与证据（Strategy & Evidence）——上游之魂收尾

> 状态：设计稿（2026-11-18 起草）。前置事实：M11 决策环四票全闭环
> （P0.5 管道挂 regime / P1 市场环境页 / P2 时段驾驶舱 / P3 决策简报卡 /
> P4 助手 regime 工具，`2a77c98ca9`）；端点 parity 报告 LIVE=0。
> 本文回答：**决策环通了之后，链上还断着哪两节**。

## 一、M11 之后还缺什么（源码实证诊断）

| # | 断点 | 证据 | 对应上游之魂 |
|---|---|---|---|
| 1 | **DSA 15 策略资产在库但「断头」**：`StrategyLibrary`（classpath `strategies/*.yaml` 15 套，DSA 原文移植）只有研究 Agent 的 `list_strategies`/`get_strategy_detail` 两个消费方——助手不知道它、市场环境页不知道它。策略资产与 M11 刚落地的**周期位置没有接通** | YAML 带 `market_regimes` 标签（trending_up×4 / sector_hot×3 / volatile×2 / trending_down×1 / sideways×1，另有 3 套双标签），路由语义现成 | DSA：按行情路由策略框架；**框架可复用** |
| 2 | **结论读完即弃**：AI 日报 / 研究会话 / 助手会话都是流式消费品——「上个月这时候我怎么看」无法回看，结论不挂留痕的证据快照 | `ResearchSessionRegistry` / `assistant_sessions.json` 有会话留痕但无版本化快照、无对比、无导出；简报卡来源徽章是**当刻**的，不留存 | VT：research that outlives the chat；**依据可回溯** |
| 3 | **实验室移动零面**：mining 后端全量（app/mining 14 个 executor + `MiningStrategySeeder` 25 套策略基因 + e2e-mining.mjs），移动端 29 页无一字 | M11-P4 已记「战报面数据为空不做」——但数据可**自生成**（跑一次 run 即有） | TSP：策略→批量回测→晋级→战报闭环的只读面 |

**M11 公理的续集**：决策环交付了「结论可行动 + 行动有依据」，M12 交付
「**依据可回溯 + 框架可复用**」——同一个公理的时间维度延伸（当时为什么
这么判断 / 下次同类局面用什么框架）。

## 二、M12 设计：四票

### P1 周期→策略路由（DSA × TSP 合流；数据全活，零新数据面）

六阶段 ↔ DSA `market_regimes` 五标签**确定性映射**（⚠ 本仓设计映射，
非上游原生——两套词汇各自独立，映射入册偏差文档）：

| 本仓 phase | 中文 | → regime label | 命中策略 | 映射依据 |
|---|---|---|---|---|
| `rally` | 主升 | `trending_up` | 4 套（bull_trend 等） | 趋势延续：多头排列/回踩低吸 |
| `climax` | 高潮 | `volatile` | 2 套 | 过热期波动放大：风控优先框架 |
| `ignite` | 启动 | `sector_hot` | 3 套 | 「跟踪率先异动股」= 题材热度语义 |
| `ebb` | 退潮 | `trending_down` | 1 套 | 下行趋势框架 |
| `ice` | 冰点 | `trending_down` | 1 套 | 冰点是退潮的极端形态，防守同族 |
| `repair` | 修复 | `sideways` | 1 套（+双标签 1 套） | 修复期按箱体震荡对待 |

落地三件：
1. **后端**：`/api/regime/latest` 载荷加 `suggested_strategies`（映射表 +
   `StrategyLibrary.byRegimeLabel`）；映射常量集中在 app 层一处（可测）
2. **市场环境页**新增「当前阶段适配框架」区块：阶段色策略卡
   （display_name / description / 别名），点开看 `instructions` 分析框架全文；
   页脚注「分析框架非投资建议，不构成标的推荐」（DSA 同款免责口径）
3. **助手**：+`list_strategies`/`get_strategy_detail` 工具（薄封装
   StrategyLibrary，研究会话工具面同款语义移植）+ suggests「策略问股」条目

红线不变：instructions 是**分析框架**（怎么看），不是选股清单（买什么）；
助手回答只引用框架原文，不生成标的。

### P2 研究工件 MVP（VT 之魂：research that outlives the chat）

**快照（Artifact）** = 把一次判断连同它当时的依据冻结：

```json
{
  "id": "art_...", "subject": "600519.SH",        // 快照主题（股票/市场/策略）
  "source": "research|assistant|daily|manual",     // 四源
  "conclusion": "…",                               // 结论正文（源面摘要）
  "evidence": [ {"kind":"regime","ref":"latest"},  // 证据清单（来源徽章的留存形态）
                {"kind":"signal","ref":"id"} ],
  "context": { "phase":"rally", "state":"hot",     // 当时的环境快照
               "watch_count":12, "trigger_count":3 },
  "missing": ["dragon_tiger 不可用"],               // missing evidence visible
  "version": 2, "created_at": "…" }                 // 同 subject 版本序列
```

- **后端** `ResearchArtifactStore`：文件式 per-user（`AssistantSessionStore`
  同模式：`{data.dir}/user_data/research_artifacts.json`，原子写、损坏降级空）；
  API：列表（按 subject 分组）/ 创建（从三源一键固化）/ 详情 / 导出
- **三源固化**：研究会话（末条助手结论 + 工具结果清单）、助手会话（同），
  AI 日报（core 结论段 + 生成时间/模型）——`context` 由服务端取当下
  regime latest + 自选计数填充（快照时刻的真实环境，非用户手工填）
- **导出**：全史 markdown（`/export` → `text/markdown` 下载，subject 分节、
  版本倒序、证据列表化）——VT「全史导出」语义
- **移动端「研究档案」页**：subject 列表 → 版本时间线 → 详情卡
  （结论 + 证据徽章 + 环境快照 + missing 如实显示）

### P3 两版对比视图（P2 数据增量，纯前端）

- 版本 A/B 下拉 → 三段 diff：**结论**（并排对照）/ **证据**（增删高亮）/
  **环境**（phase 变化箭头：`rally → ebb`）
- 判据：版本对比回答的问题是「**什么变了**」——结论变了但环境没变
  （判断漂移）与环境变了（局面变了）是两种不同性质的复盘

### P4 实验室战报移动面（先探后做；环境风险如实）

1. **探测步（先行，半小时级）**：活体跑一次 mining auto-screen 最小窗口，
   确认 python sidecar 在本机可用、战报数据落盘
2. 跑通 → 只读移动面：run 列表（状态/区间/命中数）→ 战报详情（指标 +
   候选晋级流 MiningCandidatePromotionExe 面）
3. sidecar 不可用 → 如实延期入册（空数据面不做，M11 教训重申）

## 三、明确不做的（防漂移）

- 不做策略回测重计算 / 多市场回测（VT 重计算域红线不变）
- 不做荐股：策略卡只展示分析框架；快照只记录已发生的判断
- 映射表（P1）与快照 schema（P2）都是**本仓设计**，入册
  `docs/m12-strategy-evidence-design.md` 本身即偏差记录（不冒充上游原生）
- 不做快照自动生成（用户手动固化——自动快照会稀释「当时真的这么想」的
  留痕价值；定时留痕归 AI 日报既有面）

## 四、实施顺序与验收

| 票 | 内容 | 验收 |
|---|---|---|
| M12-P1 | 周期→策略路由 | 环境页策略区块与映射表逐值一致（GUI 活体）；助手真问「现在适合什么策略」回答与 `suggested_strategies` 一致；单测覆盖映射表全六阶段 |
| M12-P2 | 研究工件 MVP | 三源各固化一例 → 版本序列正确；导出 markdown 与 API 内容一致；missing 面如实；GUI 活体档案页 |
| M12-P3 | 两版对比 | 双版本 diff 三段渲染；环境变化箭头与两版 context 逐值一致 |
| M12-P4 | 实验室探测→面 | 探测结论如实入册（跑通才有面；不通则记录延期） |

依赖关系：P1/P2 相互独立可并行；P3 依赖 P2；P4 独立（探测先行）。
