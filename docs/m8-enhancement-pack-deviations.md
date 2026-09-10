# M8 增强能力包 — Deviations（偏差与决策记录）

> 2026-09-10 · M8 五票收口（01/01b/02/03/04）。规格基线 `.scratch/m8-enhancement-pack/spec.md`（Q1–Q6 主线按推荐锁定 + 用户情报增补）。

## A. 事件数据源零编造（spec Q2 + 用户情报增补）

fuyao **无**财报/议息日历端点（calendar 仅交易日序列）、上游 vt/dsa 无可复用资产。三条供给：① 窗口规则（法定披露截止日确定性规则，窗口期=截止前 15 交易日，日历缺→自然日近似+标注）；② 手工录入（POST /api/events，ADMIN，EVT-403 非 ADMIN）——FOMC 等外部日程**不预填**，以官方公布为准由用户录入；③ 盘前风向标（fuyao auction short-term-benchmark，窗口外/无 key/上游失败三态如实 unavailable）。

**用户情报增补（01b）**：用户提供 AKShare/baostock/Tushare 三候选——评估后取**东财 datacenter 公开端点直连**（`RPT_PUBLIC_BS_APPOIN`，AKShare 底层同源；免注册免 token 纯 HTTP JSON；实测字段 FIRST_APPOINT_DATE/三次变更/ACTUAL_PUBLISH_DATE/IS_PUBLISH 个股级粒度）。AKShare/baostock 为 Python 库，为单一功能引 sidecar 不满足 ADR-0007 判据；Tushare 需注册 token 留可配置备援。契约快照=EastmoneyClient Javadoc（上游无 docs 契约文件），port-trace 已登记 FuyaoClient M8 条目（index 三端点）。

## B. 事件 AI 为轻量单轮（spec Q3）

不复用 M5 四专家 fan-out（日报级重编排）——单事件是单点问题，单轮结构化即可。复用 `expertModel` bean（stream=false 结构化输出专用）+ ExpertAnalyst 的 2.0.2 schema 串行预热模式（JsonSchemaUtils 共享生成器 #2796 规避）。**教训：agentscope starter 在 AI_* 缺失时也装配空 key Model bean**——仅判 model==null 不够（会真发 HTTP 重试 60s），必须显式 `ModelFactory.isConfigured(env)` 前置检查（FlowTest 实测 60.19s 失败路径后修正）。

## C. 热力图数据边界（spec Q4）

fuyao THS 目录仅含 thscode/name（无成员数）；温度=指数快照涨跌幅等权（MVP）；member_count/top_gainer/top_loser 如实 null（不做成分下钻额外请求——fuyao 动态限流批量优先原则）；前端面积等比例、侧栏展示快照原文并注明 MVP 边界。tag 映射 concept→cn_concept / feature→tszs（endpoints-index.md 枚举）。四类 tag 的 region/tszs 上游快照可用性未逐一实测——degraded 面兜底。

## D. 角色库落库与热替换边界

role_id 落 agent_sessions（V28 统一建列）；continueTurn 缺省沿用会话既有角色，显式换角色经 updateRole 落库但**活跃运行时不热替换**（agent 实例重建时生效——注释已声明）；config_definitions 注册 `research.role.default`（V29，STRING USER）——设置中心既有端点直接可读写零新端点。六角色 prompt：neutral=原 SYS_PROMPT 冻结锚（单测等价断言），其余五角色=人格段+工具面同源+hithink 数据规范移植+免责尾句。

## E. 知识库雏形（spec Q6）

零页面：reports.conclusion jsonb NULL 预留列（V28 顺路）。结构化结论字段（胜率/累乘收益/对照基准/verdict）待回测结论文章化需求落地时启用。

## F. 验证面

- app：EventCalendarQryExeTest 5 + EarningsCalendarQryExeTest 6 + EventAnalysisExeTest 3 + ResearchRolesTest 5 + HeatmapQryExeTest 5；start：EventApiFlowTest 6 + HeatmapApiFlowTest 4 + ResearchSessionFlowTest 7（含 V29 实际迁移验证）；
- 全 reactor 8 模块绿；e2e-events.mjs / e2e-heatmap.mjs（cookie jar 模式，LLM/key 双分支守卫）；
- 浏览器点亮：事件日历页 / 热力图页 / 研究页角色选择器（截图）。
