# 量化交易智能工作台

集成 tick-stock-panel / Vibe-Trading / daily_stock_analysis 三上游的 A 股量化工作台（COLA 分层，Java 后端 + vendored 桌面前端）。本文件是领域词汇表，只收本项目特有概念。

## Language

**注册跟踪**:
策略注册后挂入盘后管道、每日增量模拟的长期跟踪形态；产物是净值曲线、持仓与信号流水。它是记账（发生了什么），不是告警。
_Avoid_: 策略监控、模拟盘、paper trading

**监控规则**:
用户配置的告警触发条件（条件树 + 冷却），命中产物是告警事件（弹窗 + 外推送）。它是告警（该注意了），不是记账。与注册跟踪互补：同一策略两者可并存。
_Avoid_: 策略跟踪、提醒（泛称）

**T+1 成交口径**:
本仓回测的信号-成交错日语义，默认信号日收盘、次日开盘成交（open_t+1）；当日卖出禁止当日回买；卖出受阻（跌停一字/停牌）挂起次日续卖。指成交规则族，非泛指 A 股 T+1 制度。
_Avoid_: 次日成交（不精确）、T+1 制度

**热度因子**:
由 fuyao 热榜/飙升榜排名时序派生的因子族；数据面为 per-user 按需拉取 + 本地累积，属用户数据面（非全局管道）。
_Avoid_: 热度指标（易与市场级派生指标混淆）

**降级点亮**:
数据面缺席时的统一姿态：值保持 null、不补零、不冒充，接口与注册表结构照常暴露；数据面到位即自动点亮，无需改代码。贯穿官方池、热度因子、财务因子。
_Avoid_: 优雅降级（泛称）、空值兜底（暗示补默认值）

**受管 Sidecar**:
Spring 管理的 Python worker 进程（一任务一进程、stdout/stdin JSONL 协议、资源上限），承载 Python 原生计算与用户代码执行；Java 只做编排不掺计算。与 Java 主干（移植轨）互斥分工，判据见 ADR-0007。
_Avoid_: Python 集成（泛称）、脚本调用（弱化了受管与协议语义）

**挖掘 run（mining run）**:
一次受管 sidecar 因子/策略挖掘任务：四专家口径外的全量搜索，产物是 runs/{id} 下的 factors/correlation/candidates/folds 四 parquet + manifest/summary/events.jsonl；状态机九态（queued→running→六终态），跨重启事实面在 PG 索引表。
_Avoid_: 挖掘任务（泛称）、mining job

**四专家**:
日报编排的四个并行分析视角——technical（行情技术面）/ intel（新闻舆情）/ risk（风险异常）/ specialist（策略信号），各自结构化输出 ExpertOpinion 后由 decision 汇总为 AnalysisReport；单视角缺失降级不拖垮整批。
_Avoid_: 多模型投票（暗示等权表决）、专家系统

**披露五元组**:
AI 产物强制附带的 provenance：数据覆盖率/置信度/生成时间/模型标识/风险提示，缺一 fail-closed 不落库（§10.7）。渲染为报告页横幅。
_Avoid_: 元数据（泛称）、免责声明（只是其中一项）

**AI 日报**:
盘前/午盘/盘后三时段生成的结构化报告，四专家产出经 DSA 模板结构渲染为 HTML；路由 `/ai/daily`（extensions 插槽自研页，vendored 前端无此页）。
_Avoid_: 每日报告（泛称）、研报（易与券商研报混淆）

**SYSTEM 哨兵**:
V39 物化的 id=0 用户行（不可登录），user_config_values 全局层锚点（SYSTEM_USER_ID）。两种消费语义严格分界：**借用面**（调度管道/AI 报告等无请求上下文处借「首真实 ACTIVE ADMIN」身份执行）必须排除哨兵（id>0，UserRepository.firstRealActiveAdmin 单点）——借到哨兵等于配置链永远默认层；**成员判定**（requireAdmin 族查「是否 ADMIN 集合成员」）包含哨兵（哨兵 role=ADMIN 属 V39 设计语义）。配套 SessionPrincipalFilter 会话主体验活：session 认证逐请求查库，用户已删/DISABLED 统一降级 401（杜绝漂移锁死）。
_Avoid_: 系统账号（泛称）、内置用户（不表达 id=0 与分层锚点语义）

**零编造**:
降级点亮在 AI 生成面的表达：数据缺席时明说缺席（「concept_rank 返回为空」「缺证即无依据，不解读为利好或利空」），不编排行、不补叙事、缺证即观望。与降级点亮互补——后者管数据面（值 null 不补零），前者管生成面（话术诚实）。披露五元组是其结构化承载。
_Avoid_: 诚实降级（泛称）、免责声明（只是风险提示一项）
