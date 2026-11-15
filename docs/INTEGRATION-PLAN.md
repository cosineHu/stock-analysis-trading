# 量化交易智能工作台 · 集成方案 v2

> 基准仓库：`stock-analysis-trading`（JDK 25 + Spring Boot 4.1.1，当前 pom 已满足，无需调整）
> 架构规范：**COLA 4.0/5.0 分层架构**（参考本地 `D:\MyCode\IdeaProjects\COLA`）
> 智能体框架：**AgentScope Java 2.x**（参考本地 `D:\MyCode\IdeaProjects\agentscope-java`，Apache-2.0）
> 业务参考上游（优先级从高到低）：`tick-stock-panel` > `Vibe-Trading` / `daily_stock_analysis`
> 所有上游均为 MIT/Apache-2.0（已核实），可自由移植与 vendor，仅需保留版权声明。
>
> | 版本 | 日期 | 变更 |
> |---|---|---|
> | v2.12 | 2026-11-15 | §十二 12.8 CI/CD 策略翻新：日常跳过测试类（编译门 ~1.4min）+ Actions 手动全量入口（docker 类测试唯一执行面）；§六 路线图表行补 M1–M4/M7–M9 完成注记（收敛终态对齐） |
> | v2.10 | 2026-09-09 | M4 完成 + M4.5 拆分：挖掘（mining）面按 ADR-0007 改受管 Python sidecar 直跑 TSP 原码（放弃移植、上游自动跟随），optimizer/walk-forward 随之顺延，M4 交付其未启用态（§六） |
> | v2.9 | 2026-09-06 | M2 首票勘误（vendored TSP 实测口径）：指标流水线「68 列」→ enriched 落盘 15 列 + 计算态指标列约 20（§三/§六/§12.6）；builtin 策略「28」→ 26；`backend/testfix/` 对拍模块落地（§12.6） |
> | v2.8 | 2026-09-06 | M0 主体实施：COLA 6.x-SNAPSHOT（spring-boot-4 分支）接入完成；cola-archetype-web 六模块骨架落地并编译/上下文测试通过；工程按 TSP 惯例重组为 frontend/ + backend/ 双目录 |
> | v2.7 | 2026-09-06 | 二次审视：新增 §12.11 数据规范与数据质量（canonical 标识/Normalizer/双源复权合并/契约陷阱/保留归档）；补 Agent 的 MCP 密钥归属（per-user Toolkit）；§10.6 借鉴 fuyao Agent Skill 资产 |
> | v2.6 | 2026-09-06 | 吸收 fuyao（同花顺 Financial-API）深度调研：fuyao 升并列主源 + dump 冷启动通道；新增估值/指数板块/竞价/热榜/涨停官方口径/异动解释层/基金可选域；Agent 工具经 fuyao 官方 MCP 直挂；checkpoint 扩至 6 上游 |
> | v2.5 | 2026-09-06 | 全文审视：修复 v2.1~v2.4 增补导致的模块/路线图不一致（user 域入模块树、SqliteRepo→PostgreSQL、M0 的 COLA 项外部依赖化）；新增 §十二 工程保障（安全/密钥轮换/上游ToS/可观测/幂等/对拍/容量/CI/备份/ADR） |
> | v2.4 | 2026-09-06 | §11.5 增补手机 App 端支持路线（PWA→Capacitor 壳→真原生三层）；后端配套 token 认证/设备推送注册/厂商推送通道；路线图新增 M10 |
> | v2.3 | 2026-09-06 | §十 吸收"投资科学"对标能力（市场派生指标/三时段日报/策略观察/事件驱动等）；§十一 移动端升级为一等公民（双前端 + PWA） |
> | v2.2 | 2026-09-06 | §9.7 增补三类集成配置专项设计：模型配置、消息推送配置、金融数据源配置 |
> | v2.1 | 2026-09-06 | 新增用户体系建设（§九）：业务态存储 SQLite→PostgreSQL；用户级配置中心、密钥加密存储、数据归属分层 |
> | v2 | 2026-09-06 | 改用 COLA 分层架构；智能体框架由 Spring AI 改为 AgentScope Java；checkpoint 扩展至 5 个上游 |
> | v1 | 2026-09-06 | 初版（三上游调研 + 三级 checkpoint + 路线图） |

---

## 一、上游项目调研结论速览

| | tick-stock-panel (TSP) | Vibe-Trading (VT) | daily_stock_analysis (DSA) |
|---|---|---|---|
| 定位 | A股「选股+监控+回测」工作台 | 自然语言金融研究 AI Agent | LLM 自选股每日分析/复盘 |
| 上游 | github.com/shy3130/tick-stock-panel | github.com/HKUDS/Vibe-Trading | github.com/ZhuLinsen/daily_stock_analysis |
| 规模/活跃 | ~14.5万行；日均 ~9 commits | ~23万行；极活跃 | ~19万行；日均 ~4 commits |
| 技术栈 | FastAPI + Polars/DuckDB/Parquet + React18 | FastAPI + LangChain + React19 | FastAPI + SQLAlchemy + litellm + React19 |
| 对本工程价值 | **骨架级参考**：能力路由数据层、68列指标、28策略、T+1回测、因子DSL、监控/异动；前端可整体 vendor | **Agent 运行时**：REST/SSE + MCP(66工具) 双集成面；Alpha Zoo(462因子)、多市场回测为独有价值 | **AI 分析资产**：多专家编排 prompt、报告模板、15策略YAML、14推送渠道设计 |
| 集成模式 | 后端逻辑移植为 Java（Tier C）；前端 subtree vendor（Tier B） | sidecar 容器，**经 MCP 挂入本工程 AgentScope Agent**（Tier A） | 核心流程用 AgentScope Java 重写，prompt/模板资产移植（Tier C 精神） |

**框架与数据服务层上游：**

| | COLA | agentscope-java |
|---|---|---|
| 上游 | github.com/alibaba/COLA | github.com/agentscope-ai/agentscope-java |
| 本地状态 | v5.0.0 检出 + **未提交的 SB2.7→3.3.13/JDK17/jakarta 升级（71 文件）** | main 干净同步，v2.0.2（本地 2.0.3-SNAPSHOT） |
| 对本工程价值 | 分层架构规范 + dto/exception/catchlog/extension 组件 | ReActAgent/HarnessAgent、@Tool 工具、流式事件、子Agent编排、HITL 权限、MSP/SSE、分布式状态 |
| 兼容性结论 | ⚠️ **Maven Central 的 5.0.0 是 SB2 时代产物（spring.factories 注册在 SB3+ 失效），不能直接用于 SB4**；本地工作区已迁移为 SB3.3.13 + AutoConfiguration.imports 机制，核心 6 组件 API 面极小，预计可直接用于 SB4.1（见 §三兼容性） | ✅ **项目本身基于 Spring Boot 4.0.4 / Spring Framework 7 构建测试**，有 dependabot 分支正升 4.1.1；core/harness 零 Spring 依赖；字节码 17，JDK25 运行无障碍 |

**数据服务上游（v2.6 新增）：**

| | Financial-API（fuyao 扶摇） |
|---|---|
| 上游 | github.com/HiThink-Tech/Financial-API（同花顺官方，MIT，活跃维护） |
| 形态 | REST（59 端点，全 GET + X-api-key + `{code,message,request_id,data}` 信封）+ **官方托管 MCP（4 服务 55 工具，HTTP + X-api-key，零本地进程）** + Node CLI（69 capability）+ Python SDK + 本地 marketdb(DuckDB) |
| 独有能力 | 估值快照（PE/PB/PS/PCF）、THS 指数/板块目录与成分（概念/行业/区域/特色）、集合竞价（live/final）、热榜/飙升榜/排名走势、涨停/跌停/炸板池 + 连板天梯（官方口径）、个股异动原因（带解读文本）、龙虎榜三视图（机构/游资）、财务五维指标、基金全域 28 端点、**全市场 dump（10 年日K ~945万行 / 复权事件 Parquet）** |
| 关键边界 | 无分钟K、无 tick/L2、无宏观/新闻研报（分钟+depth5 靠 TickFlow，新闻靠 DSA/VT）；动态限流无公开 QPS（官方要求批量优先、禁拆散高并发）；dump 预签名 URL ~5 分钟时效 |

**核心判断（沿用 v1，框架层更新）：**

1. **TSP 是骨架级参考**：其 React 前端仅通过 ~266 个 REST/SSE 接口与后端耦合（`frontend/src/lib/api.ts`）→ 本工程做 TSP 后端的 Java「API 兼容重新实现」，前端 vendor 进来直接用。
2. **VT 从「必备 sidecar」升级为「经 MCP 挂载的能力扩展」**：AgentScope core 自带 MCP 客户端（`Toolkit.registerMcpClient`），可将 `vibe-trading-mcp` 的 66 个工具直接挂入本工程 Agent 的工具箱（Alpha Zoo、多市场回测）。VT REST/SSE BFF 保留为备选。
3. **DSA 的多专家分析用 AgentScope Java 在进程内重写**：不再引入 Spring AI；DSA 的 prompt/模板/策略 YAML 作为资产移植。
4. **AgentScope 的 HITL 权限系统**（allow / require-approval / deny）天然适配交易场景：只读工具 allow，未来下单类工具 require-approval，确认事件经 SSE 流向前端。

---

## 二、总体架构

```
┌─────────────────────────── 量化交易智能工作台 ───────────────────────────┐
│  桌面前端（vendor TSP React18，少改动保 checkpoint）＋ 移动前端（自研 mobile-first，PWA/App 多形态，见 §十一）                              │
│  ＋ 扩展页：Agent 对话、三时段日报、策略观察、板块热力图、上游同步中心 │
└───────────────┬─────────────────────────────────────────────────────────┘
                │ REST + SSE
┌───────────────▼──────────── COLA 六模块分层 ──────────────────────────────┐
│ start          Application 启动（scanBasePackages 含 com.alibaba.cola）    │
│ adapter        REST/SSE 控制器：TSP 契约兼容端点（原生 JSON）                │
│                ＋ 工作台原生端点（COLA Response 规范）                       │
│ app            按业务域分包的用例编排（CmdExe/QryExe + AgentScope Agent）：  │
│                user/data/screener/backtest/monitor/notify/ai/integration/upstream│
│ domain         纯 Java 领域逻辑：指标流水线、策略引擎、T+1 回测撮合、因子、    │
│                监控规则、交易日历三级探针、涨跌停/限速口径 ＋ Gateway 接口     │
│ infrastructure GatewayImpl：TickFlow/fuyao HTTP 客户端、Parquet/DuckDB/     │
│                PostgreSQL/Redis、飞书/企微/邮件推送、VT/DSA REST 客户端、        │
│                AgentScope Model/Toolkit/AgentStateStore 装配               │
│ client         对外契约：*ServiceI 接口 + Cmd/Qry/DTO/ErrorCode            │
└────────────────────────────────────────────────────────────────────────────┘
   依赖方向：start → adapter → app ─┬→ infrastructure → domain → client
                                   └→ client

  运行时存储：Parquet(行情,布局兼容 TSP,全局共享) + DuckDB(分析,全局共享)
            + PostgreSQL(业务态+用户态,见§九) + Redis(session + AgentStateStore)
  智能体运行时：AgentScope Java（BOM 2.0.2）
       ├─ 多专家分析（DSA 替代）：ReActAgent×N fan-out/fan-in + 结构化输出
       ├─ ReAct 研究 Agent（VT 进程内替代）：@Tool 暴露域能力 + streamEvents SSE
       │    └─ MCP 挂载：fuyao 官方×4（55 工具）+ vibe-trading-mcp（VT sidecar）
       └─ HITL 权限：交易类工具 require-approval
```

**架构原则：**

- COLA 六模块单体（依赖方向是铁律：domain 不依赖 infrastructure，依赖倒置由 Gateway 接口完成）。
- Web 栈 MVC + `SseEmitter`（行情/监控推送）；Agent 事件流用 Reactor `Flux<AgentEvent>`（MVC 原生支持 reactive 返回值）；`webflux` 仅保留作 `WebClient` 出站。
- 虚拟线程（`spring.threads.virtual.enabled=true`）承接轮询/推送 IO 密集任务。
- **双返回风格并存**：TSP 兼容端点（供 vendor 前端）直接返回 TSP 原生 JSON 形状（跳过 Response 包装）；工作台原生新增端点走 COLA `Response/SingleResponse/MultiResponse` 规范。
- 存储分三类（详见 §九）：**全局共享数据**（行情 Parquet、DuckDB 分析、指标 enriched、交易日历——与用户无关）；**业务态+用户态**（PostgreSQL，Spring Data JDBC + Flyway）；**会话/缓存**（Redis）。SQLite 仅保留为单人自托管的轻量降级选项。

---

## 三、COLA 架构落地设计

### 3.1 模块与依赖（照抄 `cola-archetype-web` 六模块 + 依赖方向）

> **✅ M0 已实施**（2026-09-06，基于 COLA `spring-boot-4` 分支 6.x-SNAPSHOT）。工程按 TSP 惯例分 `frontend/` + `backend/` 两目录；base package = `com.cosine.stock`（统一 base package，archetype 惯例），包路径以实际代码为准，下图为规划蓝图。

```
stock-analysis-trading/
├── frontend/                               前端工作台（desktop vendor TSP / mobile 自研，见 §十一）
├── external/                               上游 subtree（M0 引入 tick-stock-panel）
├── docs/                                   设计文档 / upstream / adr
└── backend/
    ├── pom.xml                              parent（JDK25、SB4.1.1、COLA 6.x-SNAPSHOT BOM 导入）
    ├── stock-analysis-trading-client/       对外契约（零内部依赖）
    │   └── com.cosine.stock.{api,dto}       ScreenerServiceI.../Cmd、Qry、DTO、ErrorCode
    ├── stock-analysis-trading-adapter/      → app
    │   └── com.cosine.stock.web            ★web.tsp 兼容控制器 + web.workbench 原生（COLA Response）
    ├── stock-analysis-trading-app/          → client、infrastructure
    │   └── com.cosine.stock.<域>           ★按业务域分包（不按技术层）
    │       ├── user/executor/                UserRegisterCmdExe、LoginQryExe、SettingUpdateCmdExe（§九）
    │       ├── data/executor/                KlineSyncCmdExe、QuoteStreamQryExe（轮询编排）
    │       ├── screener/executor/            ScreenerRunCmdExe（两阶段过滤编排）
    │       ├── backtest/executor/            BacktestRunCmdExe（子进程/线程隔离执行）
    │       ├── monitor/executor/             MonitorRuleEvalExe、AbnormalDetectExe
    │       ├── notify/                       NotificationSendExe
    │       ├── ai/                           ★AgentScope Agent 工厂 + 多专家编排 + @Tool 定义
    │       │   ├── agent/                    AnalysisAgentFactory、ResearchAgentFactory
    │       │   ├── expert/                   TechnicalExpertAgent、RiskExpertAgent...（sysPrompt 来自 DSA 资产）
    │       │   └── tool/                     @Tool 聚合域工具（指标/选股/回测/因子；原始数据查询走 fuyao MCP）
    │       ├── integration/                  VibeMcpCmdExe、DsaFallbackQryExe
    │       └── upstream/                     UpstreamSyncQryExe（checkpoint 特性）
    ├── stock-analysis-trading-domain/        → client
    │   └── com.cosine.stock.domain          ★纯 Java，不依赖 Spring Web/框架
    │       ├── user/                         User/Config/Secret 聚合与仓储接口（§9.8）
    │       ├── market/                       交易日历三级探针、市场时段、涨跌停价、TickFlow 5档限速口径
    │       ├── indicator/                    指标流水线（enriched 落盘 15 列 + 计算态指标列约 20，double[] 增量计算）
    │       ├── strategy/                     策略接口 + 26 个 builtin（移植自 TSP）+ 评分
    │       ├── backtest/                     T+1 撮合、费用/滑点、指标统计、蒙卡回撤
    │       ├── factor/                       因子算子注册表（一期）、IC/IR/分层检验
    │       ├── monitor/                      规则条件树（AND/OR + cooldown）、异动三类
    │       └── gateway/                      ★防腐层接口：MarketDataGateway、KlineRepository、
    │                                          NotifyGateway、LlmGateway、VibeGateway、StateStore...
    ├── stock-analysis-trading-infrastructure/ → domain
    │   └── com.cosine.stock.{config,<域>}   GatewayImpl（防腐层实现，按域分包）
    │       ├── provider/                     FuyaoClient、TickFlowClient（能力路由矩阵）
    │       ├── storage/                      ParquetRepository、DuckDbViewRepository、
    │       │                                 UserJdbcRepository(Spring Data JDBC+Flyway)、RedisState
    │       ├── security/                     Spring Security 配置、token 认证（§11.5）
    │       ├── notify/                       飞书/企微/邮件/webhook GatewayImpl
    │       ├── integration/                  VibeRestClient、DsaRestClient、fuyao MCP 注册
    │       └── agentscope/                   Model 装配（OpenAI 兼容端点）、Toolkit 装配、
    │                                          RedisAgentStateStore、AgentFactory 基础设施
    └── start/                                → adapter（唯一可运行模块）
        └── com.cosine.stock.StockAnalysisTradingApplication
                                                 @SpringBootApplication(scanBasePackages =
                                             {"com.cosine.stock", "com.alibaba.cola"})
```

要点：

- **app 层按业务域分包**是 COLA 规范（`customer/`、`order/` 式），Executor 只做用例编排，「核心能力应在 Domain 或逐步下沉 Domain」（archetype 原注释）。
- **Gateway 接口定义在 domain，实现在 infrastructure**——provider/存储/推送/LLM/外部系统全部经防腐层隔离，与 TSP 的 data_providers 抽象、DSA 的 fallback 管理模式天然对齐。
- **不使用 Central 的 archetype 生成**（其 5.0.0 生成 SB2.7/JDK8 工程），按本地已升级模板手工创建。
- 定时任务：`@Scheduled` Job 类放 app 各域（或引入 cola-component-job，二期评估）。

### 3.2 COLA 组件采用清单与版本策略

| 组件 | 采用 | 用途映射 |
|---|---|---|
| `cola-component-dto` | ✅ | Response/SingleResponse/MultiResponse/PageQuery/PageResponse 工作台原生端点规范 |
| `cola-component-exception` | ✅ | BizException/SysException/Assert + ErrorCode（client 的 dto/ErrorCode） |
| `cola-component-catchlog-starter` | ✅ | `@CatchAndLog` 加在 app 的 ServiceImpl（AOP 吞异常转失败 Response；注意 v5 无 @RestControllerAdvice，Web 层全局处理需自建） |
| `cola-component-extension-starter` | ✅ | 扩展点路由：数据源按 市场×档位 差异、通知渠道扩展、策略族扩展（三级回退 biz.useCase.scenario） |
| `cola-component-domain-starter` | ✅（按需） | `@Entity` prototype 领域实体托管 + DomainFactory |
| `cola-component-statemachine` | 二期 | 监控规则生命周期/未来订单状态机 |
| test-container / unittest / job / ruleengine | 暂不 | — |

**版本策略（关键决策）：**

1. Central 的 `com.alibaba.cola:5.0.0` **不可用于 SB3/4**（spring.factories 注册机制已失效）。
2. **✅ 已完成**：COLA 升级由使用者完成并固化为 `spring-boot-4` 分支（commit `ccf5f5e feat!: 升级到 6.x-SNAPSHOT, 完成 JDK25 + Spring Boot 4.1 改造`，archetype 模板同步升至 SB4.1.1/JDK25/jakarta），组件以 `6.x-SNAPSHOT` install 至本地仓库；本工程已接入 `cola-components-bom:6.x-SNAPSHOT`（新增 cola-component-auth / common-starter 可选，暂不启用）。
3. 兜底方案：若任一组件在 SB4.1 下有阻碍，降级为**仅内联 dto/exception 两个零依赖组件**（cola-archetype-light 已示范此做法），分层结构不受影响——内联类登记入 port-trace。

**SB4.1/JDK25 兼容性评估（依据本地代码证据）：**

- dto/exception/statemachine/ruleengine：纯 Java，零 Spring 依赖，无风险。
- domain/extension/catchlog starter：仅用 `@AutoConfiguration` + `AutoConfiguration.imports` + AspectJ AOP + prototype scope + `jakarta.annotation.Resource`——这些机制在 SB4 延续；本地迁移正是 SB3 式写法，SB4 无已知破坏。
- 技术债预警：catchlog/extension 依赖 **fastjson 1.2.83**（EOL + CVE，仅用于日志序列化）——可运行，列为技术债，二期替换为 Jackson 或排除；lombok 1.18.48 + annotationProcessorPaths 已为 JDK23+ 就绪（本工程 pom 已同款配置）。

---

## 四、AgentScope Java 集成设计

### 4.1 依赖与配置

```xml
<dependencyManagement>
  <!-- 顺序：SB parent 优先管理公共依赖，agentscope-bom 其后导入收敛 -->
  <dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-bom</artifactId>
    <version>2.0.2</version>
    <type>pom</type>
    <scope>import</scope>
  </dependency>
</dependencyManagement>
```

- 核心：`agentscope-spring-boot-starter`（自动装配 ReActAgent/Toolkit/Memory）或最小集 `agentscope-core` + `agentscope-harness`。
- 模型：`agentscope-openai-spring-boot-starter`（OpenAI 兼容端点；其 compat 体系内置 DeepSeek/Kimi/MiniMax/GLM provider）；可选 `agentscope-dashscope-spring-boot-starter`。
- 状态：`agentscope-extensions-redis`（RedisAgentStateStore，复用现有 Redis）。
- 可选：`agentscope-agui-spring-boot-starter`（AG-UI 协议 SSE，`/agui/run/{agentId}`，前端协议化）。

```yaml
agentscope:
  agent:
    enabled: true
    name: "quant-researcher"
    max-iters: 20
  model:
    provider: openai
  openai:
    enabled: true
    api-key: ${AI_API_KEY}
    model-name: kimi          # 复用现有 NVIDIA 兼容端点 + kimi 配置
    base-url: ${AI_BASE_URL}
    stream: true
```

### 4.2 编程模型要点（来自源码/示例核实）

- **两个入口**：`io.agentscope.core.ReActAgent`（裸推理-行动循环）与 `io.agentscope.harness.agent.HarnessAgent`（工程化封装：workspace/压缩/子Agent/沙箱/plan mode）。
- **并发语义（2026-09-10 勘察订正，docs/research/2026-09-10-agentscope-fanout-m5.md）**：上游 javadoc「单实例单 call」为陈旧描述——实际 `callGates` 按 `(userId, sessionId)` 槽位串行、跨槽天然并行。M5 四专家为**各自单例实例**（跨实例并行，无需 AgentFactory）；M6 Web 场景可评估「单例 + 按 sessionId 天然隔离」，不强制每请求建实例。
- **工具**：`@Tool`/`@ToolParam` 注解方法 + `Toolkit.registerTool()`（反射生成 JSON schema）；支持 ToolGroup 分组、并行批执行、MCP 客户端注册。
- **流式**：`Flux<AgentEvent> streamEvents(...)`，31 种类型化事件（TextBlockDelta/Thinking/ToolCall*/RequireUserConfirm...），Controller 直接以 `TEXT_EVENT_STREAM` 返回。
- **结构化输出**：`call(msg, Class<T>)` + `msg.getStructuredData()`（失败无自动重试，`hasStructuredData()` 自行兜底）。⚠️ **2.0.2 实施注意**：`doStructuredCall(Class)` 每次 call 经共享 victools SchemaGenerator 重生成 schema（非线程安全，修复 #2796 仅上游 main）——M5 实际走**启动期 JsonNode schema 缓存 + `call(msgs, JsonNode, ctx)` 重载**绕开（`ExpertAnalyst`，升 BOM 前所有结构化调用照此模式）。
- **多 Agent 编排（v2 无 Workflow 类）**：① HarnessAgent + `SubagentDeclaration`（`agent_spawn`/`agent_send`，同轮 spawn 默认并行，子事件带 `source` 路径）；② service 层 fan-out/fan-in 多个 ReActAgent；③ Gateway 多 Agent 路由。
- **记忆/会话**：上下文存于 `AgentState`（按 userId+sessionId），持久化 `AgentStateStore`（InMemory/JsonFile/Redis 扩展）；长期记忆 LongTermMemory 接口。

### 4.3 两个 Agent 应用的落地设计

**A. 多专家每日分析（DSA 替代，M5）**

```
app/ai/AnalysisOrchestrateExe
  ├─ fan-out: 4 个 ReActAgent 专家（sysPrompt 移植自 DSA 的 prompt 资产）
  │    technical / intel(新闻舆情) / risk / specialist(15 策略 YAML 注入)
  │    各自 call(ctxPack, ExpertOpinion.class, ctx) 结构化输出，Mono.zip 并行
  ├─ fan-in: decision 专家汇总 → AnalysisReport
  ├─ 渲染: Thymeleaf 模板（翻译自 DSA templates/*.j2）→ 报告页 + 推送
  └─ 会话: RedisAgentStateStore（跨日上下文）
```

**B. ReAct 研究 Agent（VT 进程内替代 + VT 能力挂载，M6）**

```
app/ai/ResearchAgentFactory（每请求实例）
  ├─ Toolkit 注册 @Tool（仅自研聚合域工具，原始数据查询走 fuyao 官方 MCP）:
  │    get_indicators / run_screener / run_backtest / get_factor_ic
  ├─ Toolkit.registerMcpClient(fuyao ×4)           ← 同花顺官方托管 MCP（HTTP+X-api-key，零本地进程）:
  │    a-share / a-share-index / fund / meta 共 55 工具（行情/财务/估值/板块/热榜/龙虎榜）；
  │    meta 消歧"茅台"→600519.SH；anomaly-analysis-list 为 REST-only 仍走 provider 周期拉取
  ├─ Toolkit.registerMcpClient(vibe-trading-mcp)   ← VT sidecar 的 66 工具
  │    （Alpha Zoo 因子、多市场回测、SEC/EDGAR 等只读工具直接可用）
  ├─ streamEvents() → adapter SSE → 前端 Agent 对话页（事件流渲染）
  ├─ 权限: 只读工具 allow；(未来)下单类工具 require-approval → HITL 确认事件流
  └─ Key 归属: Toolkit 每请求构建——fuyao MCP 与 LLM 优先用当前用户密钥（§9.7），
       用户未配置则回退 SYSTEM 池（AgentScope Toolkit 在 build 时深拷贝，支持此模式）
```

### 4.4 兼容性与风险清单

- ✅ 项目本身基于 SB 4.0.4 / SF 7 / reactor 2025.0.2 构建测试；dependabot 正升 4.1.1；core/harness 零 Spring 依赖。
- reactor-core 版本与 SB4.1 BOM 对齐：BOM import 顺序让 spring-boot-dependencies 优先，冲突时显式收敛。
- native 库 tree-sitter（harness Bash 工具）/sqlite-jdbc：JDK25 常规可用；不启用对应功能可排除。
- 迭代速度快（2.0.0→2.0.2 三周）：**锁 BOM 版本 + checkpoint 跟进**（§五 frameworks 节）。
- 单实例串行 call：工厂模式规避（官方示例同款）。

---

## 五、★Checkpoint 机制（扩展至 6 个上游）

### Tier A — 制品级固定

`docs/upstream/upstream-lock.yaml` 两节：

```yaml
sidecars:                        # 运行时容器
  vibe-trading:    { repo: https://github.com/HKUDS/Vibe-Trading,
                     pinned_commit: <sha>, integration: [mcp://vibe-trading-mcp, rest+sse://127.0.0.1:8899] }
  daily_stock_analysis: { repo: ..., pinned_commit: <sha>, note: 过渡期, Java ai 域成熟后退役 }

frameworks:                      # 构建期依赖
  agentscope-java: { repo: https://github.com/agentscope-ai/agentscope-java,
                     version: 2.0.2,            # BOM 固定
                     verify: [编译+Agent冒烟], cadence: 月度 }
  cola:            { repo: https://github.com/alibaba/COLA,
                     version: 6.x-SNAPSHOT, branch: spring-boot-4,   # 使用者维护的 JDK25+SB4 改造分支
                     note: Central 5.0.0 不可用于 SB4; 6.x 组件已 install 并接入本工程 }
  financial-api:   { repo: https://github.com/HiThink-Tech/Financial-API,
                     version: docs@2026-08-27,        # docs/api 契约快照（10 个契约文件为唯一源）
                     note: Java 按契约手写 REST 客户端; 官方 MCP 直挂; port-trace 登记 FuyaoClient↔docs/api }
```

升级流程统一：fetch → `git log <checkpoint>..HEAD`/release notes → 更新 lock → 升级 → 冒烟（agentscope 需编译级验证；COLA 需重 install 组件）。

### Tier B — git subtree vendor（TSP 前端/文档/tiers.yaml）

```bash
git remote add tsp https://github.com/shy3130/tick-stock-panel.git
git subtree add  --prefix=external/tick-stock-panel tsp main --squash   # M0
git subtree pull --prefix=external/tick-stock-panel tsp main --squash   # 每个 checkpoint
```

后端 Python 随 subtree 进入 `external/` 仅作移植参考源。选 subtree 而非 submodule：前端要持续本地修改，需要真 merge 语义。

### Tier C — 移植追溯（跨语言回移植）

1. `docs/upstream/port-trace.yaml`：Java 类 ↔ 上游源文件 + 基线 commit（含内联的 COLA dto/exception 类，若有）。
2. `scripts/upstream-sync`：对每个 trace 条目算 `git diff <baseline>..上游HEAD -- <文件>`，产出带优先级的待回移植清单（数据口径 P0 / 功能新增 P1 / 重构 P2），附 diff 片段供 AI 辅助回移植。
3. GitHub Action 每周一自动执行并开 issue；`upstream` 域暴露 REST，前端「上游同步中心」可视化 6 个上游的 checkpoint/落后度/待回移植清单。

---

## 六、路线图 v2

| 阶段 | 内容 | 验收标准 |
|---|---|---|
| **M0 基建+checkpoint** | COLA 迁移分支固化并 install 组件；六模块骨架创建（scanBasePackages 含 com.alibaba.cola）；agentscope BOM + Model bean + 最小 ReActAgent 冒烟（LLM 一问一答走通）；6 个上游 remotes（含 Financial-API）+ subtree TSP + lock/trace/sync 脚本 + 周报 Action；api-contract.md | 骨架可启动；`/ai/ping` 返回 LLM 应答；sync 产出差异报告 |
| **M1 数据层+用户体系基础** | domain/market（交易日历探针/时段/涨跌停/限速口径）；infrastructure/provider（fuyao 并列主源 + 能力路由矩阵重画 §9.7-C，TickFlow 补分钟K/depth5）+ MarketDumpImporter（全市场日K/复权 dump Parquet 冷启动：预签名 ~5min 时效、(thscode,date_ms) UPSERT、落后>7 交易日走 10 日增量否则全量）；Parquet+DuckDB；轮询+SSE；盘前盘后管道；users/auth/Redis 会话、配置中心注册表、user_secrets 加密、PostgreSQL+Flyway、设置中心骨架（§9.7/§9.8）、数据规范与双源归一（§12.11） | vendor 前端 Dashboard/分时页点亮；直读已有 TSP 数据；登录/配置/密钥三件套可用 **进度：已收口（2026-09-06，docs/m1-lightup-deviations.md）** |
| **M2 指标+选股** | domain/indicator（enriched 落盘 15 列 + 计算态指标列约 20 的增量流水线 + 市场级派生指标组 §10.1）+ strategy（26 builtin）；app/screener 两阶段编排；估值域接入（fuyao valuations：选股/监控估值条件） | Screener 页点亮；与 TSP 对拍一致 **进度：已收口（2026-09-07，docs/m2-lightup-deviations.md，票09 点亮收口）** |
| **M3 监控+推送** | domain/monitor 规则树/异动 + 异动原因解释层（§10.10）+ 竞价类规则（fuyao auction）；infrastructure/notify 四渠道 | 盘中触发→SSE 弹窗+带原因外推送 **进度：八票已收口（2026-09-08，docs/m3-lightup-deviations.md；e2e-monitor 14/14×2 真实 TSP 数据）** |
| **M4 回测+因子** | domain/backtest T+1 引擎；因子一期（含热度因子 §10.1）；SSE 进度；策略持续观察·注册跟踪模式（§10.3） | Backtest/Factors 页点亮；口径对拍 **进度：已收口（2026-09-08，docs/m4-lightup-deviations.md；optimizer/walk-forward 后由 §四十三（2026-11-14）Java 原生补全）** |
| **M4.5（2026-09-09 完成注记）** | 挖掘（mining）面按 ADR-0007 以受管 Python sidecar 直跑 TSP 原码**全量交付**（门房/端点/SSE/result/auto/availability/promote/publish/自定义因子导出，7 票全 done）；optimizer/walk-forward **顺延为独立小票（M5 后评估，ADR-0007 sidecar 判据适用）** | mining 面前端零改动点亮（e2e-mining 12/12×2 + 浏览器截图）；CI 全绿 |
| **M5 AI 多专家分析（2026-09-10 完成注记）** | 四专家 fan-out（technical/intel/risk/specialist=策略信号，prompt 移植自 DSA 资产，ADR-0008）+ 结构化输出 + 三时段日报（盘后挂 enriched 钩子非 cron）+ 报告页（extensions 插槽 `/ai/daily`）+ 推送订阅（V26）+ 披露五元组横切；DSA sidecar 退役评估已完成=ADR-0008（资产移植替代）；RedisAgentStateStore 未建（会话记忆归 reports/ai_usage_logs 域） | 每日报告可用（六票代码全落地 CI 绿；真实 LLM e2e 待 SiliconFlow 充值后 `node scripts/dev/e2e-report.mjs` 收口） |
| **M6 ReAct 研究 Agent** | ResearchAgentFactory + 自研聚合域 @Tool + streamEvents SSE + HITL；MCP 挂载 fuyao 官方×4 + vibe-trading-mcp（§4.3-B） | 工作台内自然语言研究→回测 run card；fuyao/VT 工具经 MCP 可调 **进度：六票已收口（2026-09-10，docs/m6-research-agent-deviations.md）；HITL 确认回传已补全（2026-11-14，checkpoint §十九）；vibe-trading MCP 挂载已补票（2026-11-14，checkpoint §二十，VibeMcpGateway SSE + 不可达降级，真实 sidecar 留证待部署环境）** |
| **M7 上游同步中心** | upstream 域 REST 化 + 前端页面 | 6 上游 checkpoint 可视化 **进度：三票已收口（2026-09-10，docs/m7-upstream-sync-center-deviations.md）；Tier C 真盘对拍待真实 TSP 运行环境（外部门控）** |
| **M8 增强能力包** | 事件驱动模块（§10.4）、板块热力图（§10.5）、投研角色库（§10.6）、知识库雏形（§10.9） | 财报/议息事件日历 + AI 影响分析可用 **进度：五票已收口（2026-09-10，docs/m8-enhancement-pack-deviations.md）；角色库/知识库 app 层在位（ResearchRoles/KnowledgeExe）** |
| **M9 移动端 PWA 工作台** | 自研 mobile-first 前端完整交付（骨架 M2 后即可启动，页面随里程碑增量交付，见 §十一） | 手机端完整工作台体验：看盘/自选/监控提醒/AI 日报/Agent 对话/策略观察/设置 **进度：七票已收口（2026-09-11，docs/m9-mobile-pwa-deviations.md）；2026-11 T4 复核 18 路由全真实页无结构性缺口** |
| **M10 App 端（可选）** | Capacitor 封装 workbench-mobile 成原生壳（系统推送/生物识别/应用商店分发）；后端配套 token 认证 + 设备推送注册（§11.5） | App 安装包可用，锁屏系统级推送可达 |  **进度：M10a 已收口（2026-09-11，token 认证 + 设备注册 + 版本协商 + Capacitor 壳骨架，docs/m10a-app-shell-deviations.md）；M10b 前置 = 公网部署 + 极光账号（推送实接/iOS/生物识别）** |

每阶段收尾例行一次 Tier A/B checkpoint 更新；port-trace 随代码维护。

---

## 七、风险与关键决策点（v2 汇总）

1. **COLA 版本陷阱**：Central 5.0.0 不可用于 SB4；必须依赖本地迁移版（先固化分支再 install）。兜底=仅内联 dto/exception。
2. **fastjson 1.2.83**（COLA catchlog/extension）：EOL/CVE 技术债，二期替换。
3. **AgentScope 快迭代**：锁 2.0.2 BOM，月度 checkpoint 升级；单 Agent 实例串行 call → 工厂模式。
4. **reactor 对齐**：BOM 导入顺序收敛 spring-boot-dependencies 优先。
5. **TickFlow 无 Java SDK**：按 `client.py`+`tiers.yaml` 复刻 HTTP 端点与 5 档限速语义（M1 重点核对）。
6. **指标计算选型**：主路线自研 `double[]` 增量（数学简单、数据量小）；polars-java/DuckDB SQL 备选。
7. **上游速度**：TSP 日均 ~9 commits，Tier C 月度批量 triage；数据口径类变更（涨跌停/限速/交易日探针/PIT 财务）P0。
8. **接口契约漂移**：vendor 前端 subtree pull 后 TS 编译报错即契约破损探测器。
9. **双返回风格**：TSP 兼容端点原生 JSON / 新端点 COLA Response，adapter 内分包隔离（`adapter.web.tsp` vs `adapter.web.workbench`）。
10. **工程保障类风险**（上游 ToS 多用户共享、密钥主钥单点、容量预算、管道恢复）：对策与落点统一见 §十二。

---

## 八、M0 执行清单

1. ✅ COLA 组件接入：使用者已完成 JDK25+SB4 改造（`spring-boot-4` 分支，6.x-SNAPSHOT 已 install）；本工程已引入 `cola-components-bom:6.x-SNAPSHOT`，编译与 Spring 上下文测试通过（lombok 对 JDK25 的 Unsafe 警告为已知无害项）。
2. ✅ 六模块骨架：parent + client/adapter/app/domain/infrastructure/start（依赖方向照 cola-archetype-web 6.x 模板），base package `com.cosine.stock`，scanBasePackages 含 `com.alibaba.cola`；contextLoads 通过（app 模块按规范留空，M1 建 user 域）；工程按 TSP 惯例分 `frontend/` + `backend/`（backend/ 含全部 Maven 模块与 mvnw）。
3. 引入 agentscope-bom + openai starter，`/ai/ping` 端到端走通一次 LLM 调用（parent 的 dependencyManagement 已留注释占位）。
4. 6 个上游 remote（tsp/vt/dsa/agentscope/cola/financial-api）+ subtree 引入 TSP + 初始化 `docs/upstream/{upstream-lock.yaml, port-trace.yaml}`。
5. `scripts/upstream-sync`（本地可跑）+ `.github/workflows/upstream-check.yml`（每周一差异报告 issue）。
6. 从 `external/tick-stock-panel/frontend/src/lib/api.ts` 提取 `docs/api-contract.md` v1。
7. 仓库首提交（.gitignore 已覆盖 backend/**/target；README/NOTICE 三上游版权声明）+ GitHub Actions build&test 流水线（JDK25）。

---

## 九、用户体系与用户级配置存储（v2.1 增补）

> 背景：三个参考项目均为单人自托管形态（TSP 用 data/user_data/ 偏好文件 + secrets.json；DSA 用 .env 承载约 390 个配置键）。本工程要做多用户体系，所有用户级配置与数据必须持久化到关系库，**业务态存储由 SQLite 升级为 PostgreSQL**。

### 9.1 数据归属三分层

| 层 | 内容 | 存储 | 说明 |
|---|---|---|---|
| **全局共享** | 行情 Parquet、enriched 指标、instruments 维表、除权因子、财务 PIT、交易日历、内置策略/因子库 | Parquet + DuckDB（目录布局兼容 TSP） | 市场数据与用户无关，全局单例同步（轮询/盘后管道），所有用户只读共享；**不进用户体系** |
| **用户态** | 账号、用户配置、自选股、监控规则、自定义策略/信号、密钥、Agent 会话、报告元数据、回测记录、通知渠道绑定、审计日志 | **PostgreSQL** | 一切带 `user_id` 的数据；Spring Data JDBC + Flyway 迁移 |
| **会话/缓存** | 登录态、AgentStateStore、行情内存缓存 | Redis | 已具备 |

用户级大文件产物（报告 HTML/PDF、回测产物矩阵）不入库：落 `data/users/{userId}/...` 文件系统，DB 只存元数据与路径。

### 9.2 认证与账号

- Spring Security + Redis session（pom 已引入 session-data-redis）；表单/JSON 登录，BCrypt 密码哈希。
- 角色 `ADMIN / USER`；注册策略可配置（邀请码/开放/关闭），首个注册用户自动 ADMIN。
- 审计：登录、密钥读写、配置变更、Agent 会话操作入 `audit_logs`。

### 9.3 配置中心（用户级配置的核心）

移植 DSA 的 `config_manager + config_registry` 模式（元数据驱动的配置注册表），但写回目标从 .env 改为数据库：

```sql
config_definitions(config_key PK, category, value_type, default_value,
                   scope,            -- SYSTEM(全局) / USER(用户级) / READONLY
                   validation_rule,  -- json schema 片段或表达式
                   description, sort)
user_config_values(user_id, config_key, value jsonb,
                   updated_at, PK(user_id, config_key))
```

**生效优先级链**：代码默认值 → `config_definitions.default_value` → SYSTEM 全局值 → USER 用户覆盖 → 用户密钥（最高，对齐 TSP「secrets.json 优先于 .env」的语义）。

上游配置的归属映射（port-trace 同步登记）：

| 上游配置 | 归属 | 落点 |
|---|---|---|
| TSP `data/user_data/preferences`（轮询间隔、数据源路由选择、监控开关…30s 持久化） | USER | `user_config_values` |
| TSP `secrets.json`（TickFlow/fuyao key） | USER | `user_secrets`（加密） |
| TSP `tiers.yaml`、市场时段、交易日探针参数 | SYSTEM（管理员） | SYSTEM 级 config |
| DSA 390 个 env 键中用户相关子集（股票池 STOCK_LIST、推送渠道、AGENT_MODE、分析频率…） | USER | 经 config_definitions 注册表化管理 |
| DSA 数据源优先级链 | SYSTEM | 全局数据层策略 |

### 9.4 核心表清单（首批）

```sql
users(id, username, password_hash, nickname, role, status, created_at)
watchlists(id, user_id, name, sort) / watchlist_items(watchlist_id, symbol, sort, note, added_at)
monitor_rules(id, user_id, rule_type, name, condition_json, channels, cooldown_sec, enabled)
custom_strategies(id, user_id, kind, name, definition, version, enabled)
user_secrets(id, user_id, provider, ciphertext, iv, auth_tag, updated_at)  -- AES-256-GCM
notification_channels(id, user_id, channel_type, config_json, enabled)
agent_sessions(id, user_id, agent_type, title, created_at)
agent_messages(session_id, role, content, events jsonb, created_at)
backtest_runs(id, user_id, strategy_ref, params jsonb, status, metrics jsonb, artifact_path)
audit_logs(id, user_id, action, detail jsonb, created_at)
```

密钥安全：服务端主密钥（env 注入，不入库）+ AES-256-GCM 加密 `user_secrets`；任何查询接口只回脱敏掩码（`sk-***abc`）；明文仅在调用 provider 的瞬间于内存解密。

### 9.5 多用户并发模型

- **行情轮询/指标计算/数据同步：全局单例**（虚拟线程任务），不随用户数放大；监控引擎评估 = 全局 enriched 快照 × 各用户启用规则（用户规则带 quota 与 cooldown，天然防风暴）。
- **回测/Agent 会话：按用户配额**（config 定义 `quota.backtest.daily` 等），线程池隔离，产物按 user_id 归档。
- VT/DSA sidecar 保持全局单实例，经 `integration_accounts(user_id, provider, external_ref)` 做用户↔外部会话映射。

### 9.6 部署形态

- docker-compose：`app + postgres + redis`（+ 可选 sidecars）；PostgreSQL 数据卷持久化。
- 单人自托管降级：`spring.profiles.group` 提供 `standalone` profile，PostgreSQL→SQLite（表结构同构，Flyway 双方言脚本），适合不想装 PG 的极简部署。

### 9.7 三类集成配置专项设计（v2.2 增补）

模型、推送、数据源三类配置共用一套机制：**schema 校验（config_definitions 注册）+ 密钥加密（secret_ref 引用）+ 连通性测试端点 + 启停/默认 + 生效链**；设置页按此三分组（对齐 DSA Web 设置页的分组体验）。

#### A. 模型配置（LLM）

```sql
user_llm_configs(id, user_id, name,
                 provider_type,      -- openai_compatible / dashscope / deepseek / kimi / glm / minimax / ollama
                 base_url, model_name, params jsonb,   -- temperature/maxTokens/stream/thinking
                 purpose,            -- EXPERT_ANALYSIS / RESEARCH_AGENT / REPORT / DEFAULT
                 enabled, is_default)
```

- 生效链：**用户 purpose 级配置 → 用户默认 → SYSTEM 公共模型（管理员配，可经代理网关隐藏 key）→ 引导配置**。
- AgentScope 落地无障碍：core 零 Spring 依赖，`AgentFactory` 每请求按用户配置运行时构建 `OpenAIChatModel.builder().baseUrl(..).apiKey(..).build()`（compat 体系内置 DeepSeek/Kimi/GLM/MiniMax）；Dashboard 多专家/研究 Agent 可用不同 purpose 的模型。
- 配额与用量：`quota.ai.daily_tokens`（对齐 TSP `AI_DAILY_TOKEN_BUDGET`）；调用记录入 `ai_usage_logs`（user/model/purpose/tokens/latency）供前端用量展示与熔断。
- `POST /settings/llm/{id}/test` 连通性测试（一次最小补全）。

#### B. 消息推送配置

```sql
notification_channels(id, user_id, channel_type,    -- feishu_webhook/wecom_webhook/email/generic_webhook/...
                      config_json, enabled)          -- 敏感字段(smtp密码/webhook签名secret)存 secret_ref 引用
notification_routes(id, user_id, event_type,         -- MONITOR_HIT/ABNORMAL/REPORT_READY/BACKTEST_DONE/SYSTEM
                    channel_ids bigint[], throttle_sec, quiet_hours)   -- 免打扰时段+聚合降噪
```

- 渠道 schema 由注册表定义（每种 channel_type 一个 JSON Schema，fail-closed 校验，对齐 TSP 自定义源的校验风格）。
- 连通性测试：`POST /settings/notify/{id}/test` 发送测试消息（对齐 DSA 渠道探测）。
- 路由与降噪：事件→渠道多对多映射 + throttle + 免打扰 + 聚合（融合 DSA notification_routing/noise 与 TSP cooldown 设计）；语音播报/系统通知属前端偏好，走 user_config_values。

#### C. 金融数据源配置（注意边界：全局管道 vs 个人按需）

```sql
-- SYSTEM 层（管理员）：全局行情同步管道的 key 池与能力路由
sys_data_source_pool(provider, credentials_encrypted, tier, weight, enabled)  -- key 池化, 对齐 TSP pools.py
-- USER 层：用户自己的数据源凭证与路由偏好
user_data_sources(id, user_id, provider,          -- tickflow / fuyao / custom_yaml
                  credentials_encrypted, tier, capabilities jsonb, enabled)
user_dataset_routing(user_id, dataset,            -- daily/realtime/minute/depth5/adj_factor/financial
                     provider, priority)
```

- **用途边界（关键）**：全局轮询/盘后同步只消费 SYSTEM key 池（市场数据全局共享，不随用户数放大，避免配额互抢）；**用户 key 仅用于用户触发的按需取数**——研究 Agent 工具调用、自定义源、盘外补充数据。用户可 opt-in 把 key「捐入」全局池（管理员可见、计贡献）。
- **能力路由矩阵（fuyao 升为并列主源）**：fuyao 独有 = 估值 / THS 指数目录与成分 / 竞价 / 热榜 / 涨停池族 / 异动原因 / 基金 / 全市场 dump；与 TickFlow 互备 = 日K / 快照 / 复权 / 财务；TickFlow 独有 = 分钟K / depth5。**限速双口径**：TickFlow 为 rpm×batch（档位表）；fuyao 为动态限流（无公开 QPS，官方要求批量优先、禁拆散高并发）→ provider 退避策略：4001 指数退避 ≤3 次，1xxx/2xxx 调用方错误不重试，3002 数据未就绪禁止补零。
- 自定义数据源：TSP 的 YAML 声明式源改造为用户拥有的 `custom_source_definitions(id, user_id, yaml_content, validation_status)`，fail-closed 字段校验（pct_unit 等）照搬。
- 能力探测：`POST /settings/datasource/{id}/probe` 按档位探测能力并回写 capabilities（对齐 TSP policy 的档位探测）。

### 9.8 路线图影响

- **M1 扩展为「数据层 + 用户体系基础」**：users/auth/Redis 会话、config_definitions 注册表 + 优先级链、user_secrets 加密存取、audit_logs；PostgreSQL + Flyway 接入；设置中心骨架覆盖 §9.7 三类配置的表结构与 test/probe 端点。
- M2 起所有用户级功能（自选/规则/自定义策略/回测记录）一律挂 user_id；api-contract.md 标注 TSP 兼容端点中需要注入用户上下文的子集（watchlist、settings 等原本读单一偏好文件的端点）。
- M5/M6 的 AgentFactory 按用户模型配置构建 Model（purpose 分流）；监控/报告事件经 notification_routes 路由推送。
- COLA 映射：domain 增加 `user` 域（User 聚合、Config 聚合、Secret 值对象）+ `gateway/UserRepository、ConfigRepository、SecretRepository`；infrastructure 落 Spring Data JDBC 实现。

---

## 十、产品能力增强（v2.3 增补，源自"投资科学" touzikexue.com 对标）

> 对标结论：其量化引擎深度弱于我们的 TSP 基座（回测/因子/监控），价值在**产品形态、指标方法论、AI 可信度披露、商业化设计**四类工程之外的 Know-how。以下为吸收清单。

### 10.1 市场级派生指标体系（高优，落 domain/indicator）

在 68 列个股流水线之外新增"市场聚合指标"组，与个股指标同构（enriched 快照聚合，日频全量 + 盘中增量）：

- **市场宽度**：右侧占比（站稳关键均线的家数/全市场）等族
- **市场集中度**：涨幅/成交额头部集中度
- **市场温度计**：0-100 复合分（趋势广度/上涨参与度/流动性/投机活跃度，权重经 config_definitions 用户级可调）
- **活跃市值指数**：活跃成交市值口径的自定义指数
- **财务打分**：0-100、TTM 口径、同行比较，**强制披露置信度/覆盖率/风险提示**（见 §10.7）；数据底座 = fuyao 财务五维指标（financials/indicators：成长/盈利/偿债/营运/现金流，report=YYYY-[1-4]）+ 估值快照
- **热度因子（M4 入因子库）**：fuyao 热榜/飙升榜 + 个股排名走势时序 → 排名水平/变化率因子

### 10.2 三时段 AI 日报（M5）

盘前（09:00 数据就绪）/ 午盘（11:35）/ 盘后（15:30 enriched 完成后）三个 `@Scheduled` 触发，各自不同的信息包与 prompt 模板（盘前=隔夜外盘+竞价风向（fuyao auction snapshot / short-term-benchmark）；午盘=上午半日复盘+下午观察点；盘后=全天+enriched 指标+明日预案）。复用 M5 多专家编排；产物入 reports 并经 notification_routes 推送（含 IM/移动端 Web Push）。

### 10.3 策略持续观察·注册跟踪模式（M4）

`backtest_runs` 增加"注册跟踪"模式：策略注册后每日盘后增量执行，生成信号流水与模拟净值曲线；前端策略观察页展示净值/持仓/信号历史。等于把一次性回测升级为长期模拟跟踪产品形态，复用回测引擎逐日增量能力。

### 10.4 事件驱动模块（M8）

`domain/event`：财经事件日历（议息/重磅政策/财报披露窗口）+ 事件影响 AI 分析（挂 M5 专家能力）。数据源：fuyao 盘前风向标、公告/财报日历接口；监控规则可挂事件类条件（如"美联储议息前 N 日"）。

### 10.5 板块热度热力图（M8）

数据源落实：fuyao THS 指数目录（概念/行业/区域/特色四类 tag）+ 成分股 + 指数行情快照（仅当前成分、无历史调入调出）。

ECharts treemap（市值等比布局、涨跌温度着色、点击下钻板块成分），经 **TSP 前端 extensions 扩展页插槽**实现——不侵入 vendor 主工程代码，保持 checkpoint 合并顺畅。

### 10.6 投研角色预设库（M8）

AgentScope sysPrompt 角色库（价值投资/短线情绪/风控审查/产业研究/宏观等），config_definitions 管理（可用户级自定义）；研究 Agent 与 IM Bot 通道共用同一角色库。另：Financial-API 仓库的统一 Agent Skill（`skills/hithink-finance/SKILL.md`，内含批量优先、代码后缀、时间参数等数据使用规范）可作为数据工具使用规范的 prompt 资产直接借鉴。

### 10.7 AI 可信度披露规范（横切规范，M5 起强制）

所有 AI 产物（日报/个股分析/财务打分/Agent 结论）统一附加：**数据覆盖率、置信度、生成时间、模型标识、风险提示**五元组；在 ai_usage_logs 之上增加产物级 provenance 元数据。此规范来自对标站财务打分页的"置信度/覆盖率/风险提示"设计，是对 AI 输出做可信度工程的关键实践。

### 10.8 商业化预留（默认不建设）

对标站的会员订阅/付费专享/agentCredit 点数计费：`ai_usage_logs` 已具备计量基础，点数换算/扣费/付费墙**仅在开放运营时启用**（加 billing 域）；免责声明页与"关于"页纳入前端信息架构（无论是否商业化都应有）。

### 10.9 研究知识库（观察项，M8 雏形）

回测结论/策略研究"文章化"：reports 增加知识库视图（Markdown 渲染 + 结论结构化字段：胜率/累乘收益/对照基准）。优先级最低，先保证元数据结构预留。

### 10.10 监控告警解释层与涨停官方口径（M3 增强，源自 fuyao）

- **异动原因注入**：fuyao anomaly-analysis-stock（六类标签 LIMIT_UP/LIMIT_DOWN/SHARP_RISE/SHARP_FALL/RAPID_RALLY/RAPID_DECLINE + 官方解读文本 + 关键词）→ 监控推送与 AI 分析上下文附带原因，告警从裸信号升级为带解释。
- **涨停口径官方化**：涨停池（seal_money/continue_day_cnt/limit_up_reason/is_st/is_new）、炸板池（open_times）、连板天梯（梯队矩阵 + seal_nextday 次日封板）→ 真假涨停与连板梯队优先官方口径，depth5 推断降为备份。
- **龙虎榜三视图**（all/org/hot_money，游资聚合净买入）→ 游资库与短线情绪分析。
- 注意：anomaly-analysis-list（全市场扫描）为 REST-only 无 MCP 工具，由 provider 周期拉取。

### 10.11 基金全域（可选域，M8 后评估）

fuyao 28 个基金端点（资料/持仓/业绩/持有人/经理风格/诊断/募集/ETF/LOF 场内行情与历史）→ ETF 轮动策略、基金诊断页、场内基金监控。列为可选扩展域，股票主线优先。

---

## 十一、移动端策略（v2.3：一等公民，完整支持而非轻量适配）

> 决策变更：此前讨论过的"桌面优先 + IM Bot + 轻量 H5"升级为**完整移动端支持**。对标站为移动友好 + PWA 可安装形态。

### 11.1 双前端架构（关键决策）

| | 桌面前端 | 移动前端 |
|---|---|---|
| 来源 | **vendor TSP React 前端**（subtree，Tier B checkpoint） | **自研 `workbench-mobile` 工程**（mobile-first） |
| 改动策略 | 尽量零改动，仅改 api base-url 与构建配置 | 完全自主演进 |
| 定位 | 重度研究工作台（回测配置/因子平台/多面板拖拽） | **一等公民工作台**：看盘/自选/监控提醒/AI 日报阅读/Agent 对话/策略观察/设置/推送 |
| 技术栈 | React18+Vite+TS+Tailwind+ECharts/lightweight-charts（随上游） | 同族栈（React+Vite+TS+Tailwind）+ 移动组件库（Vant 或 antd-mobile），图表复用 lightweight-charts/ECharts（均有移动端触控支持） |

**为什么不把 vendor 前端改造成响应式**：TSP 前端是桌面密集面板形态（dnd-kit 拖拽、虚拟列表、多栏布局），响应式改造会大范围侵入其组件代码，与上游**每周 checkpoint 的 subtree merge 持续冲突**，直接摧毁本工程的核心特性。双前端隔离改动面，是 checkpoint 友好的唯一解。

### 11.2 契约与认证共享

- 双前端消费**同一份 api-contract**（REST + SSE）；Agent 对话走 AG-UI 协议（`agentscope-agui-spring-boot-starter`，`/agui/run/{agentId}`），双端天然复用。
- 认证共享：Redis session cookie，同域部署（桌面 `/`，移动 `/m/`），adapter 静态资源分别托管两套构建产物。

### 11.3 PWA 能力清单

- manifest（名称/主题色/图标/独立窗口 display）+ service worker（离线壳、静态资源缓存、行情页降级缓存）。
- **Web Push（VAPID）**：notification_routes 新增 `web_push` 渠道类型，监控命中/日报就绪推到手机通知栏（锁屏可收，不依赖 IM 渠道）。
- 深色模式、safe-area（刘海屏）、安装到主屏引导。
- SSE 移动端注意点：息屏/切后台断连 → 自动重连 + `Last-Event-ID` 增量补齐；行情页提供轮询降级。

### 11.4 交付节奏

骨架最早 M2 后启动（届时 kline/watchlist 契约已就绪），页面随里程碑增量交付：M2 自选/K 线 → M3 监控提醒 → M5 三时段日报阅读 → M6 Agent 对话（AG-UI）→ M9 收尾完整体验与 PWA 化。M9 验收以"手机端可完成日常工作流"为准。

### 11.5 手机 App 端支持（v2.4 增补，M10 可选）

**三形态一体的路线：一套 mobile 代码，按需逐层升级，不重复建设。**

```
workbench-mobile（React + TS，业务与 UI 主体）
   │
   ├─ 形态①  PWA            浏览器直接用 / 安装到主屏（Web Push）          —— M9
   ├─ 形态②  Capacitor 壳    同一套代码打原生安装包（iOS/Android）          —— M10
   └─ 形态③  真原生(RN/Flutter) 仅当需要重度原生能力时局部升级             —— 按需
```

- **形态② Capacitor 是 App 端的推荐首步**：直接复用 workbench-mobile 的 Web 代码打进原生壳，增量获得——系统级推送（APNs / 国内厂商通道，锁屏必达，不依赖用户打开浏览器）、生物识别解锁（Face ID/指纹）、App 图标与启动屏、应用商店/企业分发渠道。改造成本约为真原生的 10-20%。
- **形态③ 触发条件（明确列出，避免过早投入）**：需要桌面小组件（盯盘卡片）、后台常驻监听、系统级分享/快捷指令、极致交互性能之一时，才用 React Native（与 Web 共享 TS 逻辑层与类型）或 Flutter 局部重写；默认不启动。

**后端配套（App 形态落地前必须补的三件事）：**

1. **token 认证**：App 不适合 cookie-session，增加 `POST /auth/token`（access + refresh token 轮换）与设备管理/吊销端点；与现有 Redis session 并存（`auth_tokens` 表：user_id、device_id、refresh_token_hash、status、last_seen_at）。
2. **设备推送注册与通道抽象**：`device_tokens(user_id, platform, channel, token, app_version, status)`；notify 域的渠道抽象扩展 `web_push(VAPID)`（PWA）与 `apns / android_vendor`（App）。**Android 国内推送现实**：Google 服务不可用，需走厂商通道（华为/小米/OPPO/vivo/荣耀）或统一推送服务（极光/个推/UniPush）——作为 infrastructure 的 Gateway 实现可替换，初期可只接一家聚合服务。
3. **App 版本协商**：API 版本头（`X-Api-Version`）+ 最低版本/强制品更接口（`GET /app/min-version`），避免 App 商店审核周期造成的旧版本长尾兼容负担。

**成本与门槛提示（决策前须知）**：iOS 上架需要 Apple 开发者账号（年费）且金融资讯类有审核风险，个人项目可先走 TestFlight/企业签名/Android APK 直发；国内推送聚合服务有免费额度但量大有费用；App 形态带来的运营维护（版本发布、崩溃收集、热修）是持续性成本——这也是把 M10 定为"可选"并放在 M9 之后的原因：PWA 先验证移动端价值，App 壳是在验证成功后的低成本增强。

---

## 十二、工程保障与横切关注（v2.5 增补）

> v2.4 全文审视后补齐的横切关注点。均为贯穿各里程碑的持续要求，随对应里程碑落地，不单独立项；本节是 §七 风险清单中"工程保障类风险"的对策落点。

### 12.1 安全加固

- **TSP 兼容端点鉴权**：vendor 前端原为单密码（AUTH_PASSWORD）模式；统一收敛到登录体系，TSP 兼容端点同样走 Spring Security 过滤链（仅放行登录与静态资源）。
- **SSE 治理**：连接级认证、心跳保活、单用户并发连接上限、断线重连退避。
- **限流与防爆破**：per-user API 限流（Bucket4j）、登录失败锁定/验证；CORS 白名单收敛到双前端同域。
- **日志脱敏**：密钥/token 经统一 masking 门面输出；admin 敏感操作全覆盖 audit_logs。

### 12.2 密钥轮换与灾备

- user_secrets 主密钥**版本化**：密文携带 `key_version`，旧密钥保留可解密；轮换 = 后台任务批量重加密。
- **主密钥丢失 = 全部用户密钥不可恢复**：离线备份是硬要求，与 §12.9 备份演练一并执行。

### 12.3 上游服务条款合规（多用户化引入的新风险）

TickFlow/fuyao 等个人订阅 key 供全局管道服务多用户，用户量增长后可能触碰上游 ToS/商业授权边界。对策：全局池只服务聚合分析（不做原始数据再分发给用户）；预留"按用户隔离取数"降级路径（§9.7-C 的用户按需取数通道已具备）；若启用商业化（§10.8）必须先复核各上游授权条款。

### 12.4 可观测性

- Micrometer + Prometheus 指标：JVM、轮询延迟与成功率、指标计算耗时、SSE 连接数、管道任务成功率、AI token/点数消耗、配额触达率。
- 结构化日志 + traceId 贯穿 adapter→app→domain→gateway；job 运行历史表（对齐 TSP job_store 思路）。
- 管道失败告警：SYSTEM 级事件经 notification_routes 通知管理员（复用推送体系，不另建告警通道）。

### 12.5 任务幂等与恢复

盘前盘后管道、轮询任务：幂等键 = 交易日 + 任务名；进程重启后按 job 状态重建调度；admin 手动重跑入口（对齐 TSP 的脉冲修复轮思路）。

### 12.6 测试与对拍策略（移植正确性的生命线）

三环测试体系：

1. **domain 纯单元 + golden 对拍**：同一份 Parquet fixtures 双跑（TSP Python 产物 vs Java 输出），指标列（enriched 落盘 15 列 + 计算态指标列）与回测口径逐列比对；复权计算以 fuyao marketdb 公式（含配股 ratio：`prev_close×(1+s+r) / (prev_close−d+r×p)` 累乘）为第二对拍基准；对拍 harness 独立成 `testfix/` 模块，M2 起强制——任何口径变更必须附对拍证据。
2. **integration**：Testcontainers（PostgreSQL/Redis）+ provider 层 WireMock 录制回放（不依赖真实上游跑 CI）。
3. **契约测试**：api-contract 驱动 schema 校验/TS 类型生成，PR 上对 vendored 前端跑 tsc 作契约破损探测器。

### 12.7 容量与性能预算（初值，M1 压测校准后回填）

- 全 A 日线 10 年 ≈ 1300 万行 × 14 基础列：全量驻留内存不可取（double[] 约 1.5GB）→ 热数据驻留（近 N 年 + 自选/候选池）+ DuckDB 冷查；指标增量计算对标 TSP ~50ms/轮量级。
- SSE 并发 = 用户数 × 常开页面数，单实例百级连接内可行；Hikari 连接池按用户数估算；虚拟线程警惕 `synchronized` 引起的 pinning（领域代码用 ReentrantLock）。
- M1 末做一次基准压测（轮询链路 + SSE 并发），实测数字回填本节。

### 12.8 CI/CD

GitHub Actions：build（JDK25）+ upstream-check 周报（§五）；PR/push 上 vendored 前端与 mobile tsc 探测（路径过滤）+ endpoint-guard 双守线（未移植端点基线 + e2e 断言防腐审计）。

**测试执行策略（2026-11-15 用户决策，checkpoint 补记·十三/十五）**：日常 push/PR **跳过测试类**（`-DskipTests` 编译门，~1.4min）；全量测试经 Actions 手动触发（勾 `run_tests`）——testcontainers 持久化测试与 start 全部 FlowTest 的唯一执行面是 CI，手动入口是它们的生命线。收益换风险的显式记录：只落在 docker 类测试上的回归会静默存活至下一次手动全量；本地可跑单元面（app/domain/adapter）照常本地验证。历史实验：`-T 1C` 保留（-14%）；`forkCount=2` 回退（补记·十一）；依赖漏洞告警已开启（补记·十六）。

### 12.9 备份与恢复

PostgreSQL 定时 pg_dump + Parquet 数据目录快照 + 主密钥离线备份；恢复流程演练一次并落成 runbook（`docs/runbook/`）。

### 12.10 决策固化（衔接 /to-spec 实施流程）

进入实施前将 v2.x 关键决策写成 ADR（`docs/adr/`）：COLA 分层、AgentScope 选型、存储三分层（Parquet/DuckDB/PostgreSQL/Redis）、双前端与移动三形态、三级 checkpoint、用户体系与配置中心。配套 AGENTS.md / CONTEXT.md 供后续 agent 会话共享词汇与导航。

### 12.11 数据规范与数据质量（v2.7 增补——双主源引入的直接后果）

fuyao 升为并列主源后，TickFlow 与 fuyao 在标的标识、Parquet 列 Schema、复权事件口径上并不一致，若不在 provider 之后统一规范化，M1 落库即埋雷：

- **标的统一标识**：内部 canonical = 同花顺 thscode（`600519.SH`，THS 指数 `.TI` 自然兼容）；instruments 维表维护 TSP symbol ↔ thscode 映射；存储、API、前端全线统一 thscode。
- **规范化层（Normalizer）**：所有 provider 产出经 Normalizer 转为内部 Parquet schema（读侧保持 TSP 兼容布局：14 基础列 + `date=` 分区）；fuyao dump 列（thscode/date_ms/未复权 OHLCV）与逐只端点字段在此归一（时间戳→交易日、手/股单位、null 语义保留不补零）。
- **双源复权事件合并**：TickFlow adj 因子与 fuyao 事件流（含配股 allotment_ratio/allotment_price，口径更完整）以"事件并集 + 来源标记"落盘；前复权因子以 fuyao 口径为主推导、TickFlow 校验，逐标的差异超阈值（默认 0.1%，config 可配）告警人工裁定——这是 §12.6 对拍之外的日常数据质量闸门。
- **契约陷阱固化进 FuyaoClient**：时间参数毫秒/日期两种形态不可混用；limit/offset 与 page/size 两种分页模型不可混用；null=未披露禁止补零；dump 预签名 URL ~5 分钟即取即用；快照 `timestamp`=数据就绪时间（仅作新鲜度判断，不当作行情时间）。
- **数据质量可观测**：盘后校验 job 指标入 §12.4——日K 缺失率（应到未到）、双源差异率、异常值（涨跌幅越界/量为 0 价变），阈值 config 可配。
- **数据保留与归档**：日K/公司行动/财务长期保留；分钟K 与 depth5 保留窗口默认 N 年（config 可配），过期移入冷归档目录（DuckDB 仍可查），控制 Parquet 体积无限膨胀。
