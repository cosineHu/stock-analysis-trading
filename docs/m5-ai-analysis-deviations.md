# M5「AI 多专家分析」偏差与验证记录（票01-06 收口）

里程碑：M5「AI 多专家分析」（ADR-0008 资产移植 + AgentScope 编排，票01-06）。
日期：2026-09-09/10。提交链：5801d28ca（票01 编排底座）→ f3fcafdc8（票02 四专家
fan-out）→ fd9e2f427（票03 报告存储/渲染/页）→ 0d2d74e9b（票04 三时段调度）→
5e5d4d188（票05 推送+订阅+披露横切）→ 本票 06（e2e + ADR 复核 + deviations）。

## A. 端点映射与契约

- `/api/ai/reports` **自定义形状、非 TSP 对齐**（票03 工单明示）：TSP vendored
  前端无日报页（上游 tick-stock-panel 无此业务面），无可对齐契约；投影沿用本仓
  TSP 惯例——snake_case 字段、`safe()` 错误回显、分页护栏 fail-closed 400
  （size 1..100 / page ≥ 0）。列表 `{items,page,size,total}`（trade_date DESC），
  详情附 `content_html`，不存在 404 `REPORT-NF` safe() 回显 id 不泄露额外信息。
- 报告为**系统级产物无用户隔离谓词**（V24 表无 user 维度）：登录即可读，由
  WebSecurityConfig anyRequest.authenticated 承载，控制器内 `currentUserId()`
  纵深一致（MiningTspController 登录门面同风格）。
- `content_html` 为 Thymeleaf 自家模板输出（非不受信输入、全 th:text 转义）；
  前端 extensions 页 iframe sandbox 受控渲染（禁脚本禁同源）是纵深防御而非
  XSS 主防线——页面注释已登记该定位。
- 写入端点零 HTTP 面：落库归票04 调度编排链（app 层直接调仓储），控制器纯只读
  薄面——无手动触发端点（对 e2e 触发面的影响见 G 节）。

## B. AgentScope 2.0.2 并发 SchemaGenerator 隐患与 JsonNode 缓存绕开（票01）

- **隐患**：2.0.2 `ReActAgent.doStructuredCall` 对 `call(msgs, Class, ctx)` 每次调用
  都重新 `JsonSchemaUtils.generateSchemaFromClass`（javap 字节码核对），且其静态
  共享 victools SchemaGenerator 非线程安全——四专家并发 fan-out 下单纯「启动期
  预热一次」不能使后续并发调用安全。
- **绕开方案**：启动期/首用前**串行**生成 schema 缓存为 `JsonNode`
  （ExpertOpinionSchemaWarmupTest 断言形状：六线字段 required、raw 不进 schema），
  此后全部走 `call(msgs, JsonNode, RuntimeContext)` 重载
  （`generateSchemaFromJsonNode` 只过 Jackson、不触 victools），运行期完全绕开
  共享生成器。升级 BOM 吸收 agentscope-java#2796 修复后可回退 Class 重载。
- 结构化绑定收紧：首跑真实 LLM 暴露「字段默认非必填 → expertId 漏填」——
  ExpertOpinion 六线字段改 `@JsonProperty(required=true)` + 门面回填兜底；
  结构化失败不抛（原文入 `raw` + confidence=LOW 降级，safe() 错误回显截断）。
- 真实 LLM 冒烟（ExpertAnalystSmokeTest，AI_API_KEY 守卫 + @Timeout(180)）曾
  真实命中 SiliconFlow DeepSeek-V4-Flash（3.4s 结构化 JSON 成功绑定）；随后账户
  余额耗尽改 **assumption 中止（skip 留降级原因）**——提供方不可用不打假绿也
  不打红 reactor。充值后重跑即恢复全断言。

## C. 编排语义（票02）

- **zip fail-fast 规避**：`Mono.zip` 任一 error 即取消其余流——四专家各自经
  `guarded(...)`（`timeout(slice)` + `onErrorResume` 降级为「该视角分析缺失」
  占位 opinion）**之后**再 zip 汇合，单专家超时/异常不拖垮整批（§4.2 并发语义）。
  `AI-101`（AI 未配置）fail-closed 例外：不上降级、直接编排失败——不产「全员
  缺失」的假报告。
- **超时预算切片**：fan-out 预算 8min ÷ 4 专家 = 单专家 2min slice；decision
  汇总独立 150s；调度层 `GENERATION_TIMEOUT` 11min 兜底 block（票04 消费）。
- **分歧显式化**：DSA `src/agent/disagreement.py` 方向分桶 + conflict_type
  （mixed/aligned/with_neutral/insufficient）移植；`mixed_directional_signals`
  强制 summary 列「分歧点」——四专家口径冲突不静默合并。
- 四专家为独立 ExpertAnalyst 实例（§4.4 单 Model 实例多 agent 槽位串行语义）：
  实例天然并行、不共享可变状态，AgentScope 不可 mock 面以 ExpertCall/DecisionCall
  函数式接口适配（24 例编排单测零真实 LLM）。

## D. 调度语义（票04）

- **盘后档非 cron**：实现 `PipelineCompletionListener` 挂 M1 盘后管道
  SUCCEEDED 完成信号（enriched-update 为其步骤）——「enriched 完成信号后置钩子」，
  非硬编码 15:30；skipped 幂等跳过不回调。盘前/午盘为窗口轮询（09:00 / 11:35
  北京时间，60s fixedDelay tick，PipelineScheduler 同风格自管单线程）。
- **降级不跳过**：非交易日跳过（M1 交易日历探针，探针缺席回退周几近似）；盘前/
  午盘数据包缺失**不跳过**——输入包以「（缺失）」降级组装照常生成，
  provenance.dataCoverage 如实下降（不产假数据也不缺报告）。
- **幂等复用**：UNIQUE(period,trade_date) 三重防重复——触发前查复用、
  DataIntegrityViolationException 并发冲突归复用；复用分支不经过 notify =
  不重推（票05 挂载点语义）。
- **失败 fail-closed**：编排失败（含 LLM 402）FAILED 留痕下轮窗口重试，绝不落
  半份报告；票05 五元组横切 `assertCompleteProvenance` 缺一同样 fail-closed
  不落库（调度链捕获为 FAILED 留痕）。
- 周度自动挖掘消费并入同一 tick：V25 `last_triggered_date` 留痕（重启/多轮 tick
  不重复发起）+ MINING-DUP（同参 run 在跑）视同已触发留痕；调度无用户上下文借
  首个 ACTIVE ADMIN（PipelineJobRunner 先例）。

## E. 推送与订阅（票05）

- V26 两键 **USER scope**：`report.subscribe.enabled`（BOOL，default false）——
  **显式 opt-in**，订阅集合按 user_config_values 显式 true 行查询
  （jsonb 等值匹配、排除 SYSTEM 层 0 号用户），**不做 SYSTEM 层全局放量**
  （防一次误配全员轰炸）；`report.subscribe.channels`（STRING，default web）。
- **web 渠道语义**：仅站内报告页阅读、不外推——web-only（默认态）用户不产生
  任何外发；未知渠道值 WARN 丢弃（safe() 回显）——偏好面 fail-open、投递面
  仍走路由 fail-closed。
- 推送挂载点：落库成功后 `notify`（**幂等复用/UNIQUE 冲突分支不经过此处 =
  不重推**）；`@Autowired(required=false)` 字段注入保持票04 构造签名不变
  （null = 单测关闭推送面）；notify 契约不向调用方抛出——推送失败 WARN 留痕
  不阻断调度链。
- 分发复用 M3 `NotifyDispatchExe` 渠道类型过滤变体（原签名不动）：REPORT_READY
  路由承载实际渠道实例/免打扰/节流/secret 合并，本票不重造渠道投递；路由缺失
  sent=false WARN 留痕。
- 推送体纯文本拼装不引模板引擎（DSA report_brief.j2 信息结构移植，见 F 节）：
  详情链接 `{web-base-url}/ai/daily?report={id}` + 信号分布计数 + 核心结论首行
  （100 字护栏）+ 尾部风险提示一句（§10.8）；正文零密钥/零内部堆栈。

## F. DSA 资产移植登记（票02/03；ADR-0008）

- 来源锚点：git remote `dsa` = ZhuLinsen/daily_stock_analysis @ 089d9d26d
  （remote **保留**——prompt 资产升级时 checkpoint 跟随可再对拍；external/ 无
  dsa subtree，不新增运行时依赖）。
- prompt 资产 → `app/ai/expert/ExpertPromptAssets`：四专家 + decision sysPrompt，
  来源 `src/analysis_context_pack_prompt.py`、`templates/_macros.j2`、
  `src/agent/`（decision + disagreement）、`src/report_schema.py`；信息段结构 =
  数据段约定 → 视角指令 → 数据限制 → 输出要求。
- 模板资产 → `report_close.html`（classpath，Thymeleaf）：DSA
  `templates/report_markdown.j2` 信息结构移植（标题行/信号分布汇总计数/dashboard
  四段 intelligence·core_conclusion·battle_plan·data_perspective/逐专家段/数据
  来源披露尾注；五元组缺一占位「（缺失）」+ 顶部披露不完整警示，fail-closed
  不静默补零）。
- 摘要资产 → `ReportNotifyExe.briefOf`：DSA `templates/report_brief.j2` 信息
  结构（信号分布计数 + 核心结论首行）纯文本移植，复用 ReportRenderExe.signalCount
  口径（「无」/占位不计）。
- **不随迁**：DSA 数据采集面（tushare/baostock 采集器）——本仓数据面由 M1
  provider 体系承接（ADR-0008「资产移植、运行时替代」裁决的另一半）。

## G. 验证面声明

- **LLM 余额耗尽（收口前置）**：SiliconFlow 账户余额不足实测——e2e-report.mjs
  探测步 `HTTP 402 code=30001（insufficient balance）`（票01 冒烟期记录为
  code 3000，同账户欠费语义）。真实生成链（编排→渲染→落库→推送）未在本机
  走通。**充值后收口 = 一条命令**：`node scripts/dev/e2e-report.mjs`（探测通过
  自动进入 LLM 分支：调度窗口挂等触发 → 轮询报告落库 → provenance 五元组断言
  → web 渠道留证 → 幂等复跑）。注意调度窗口依赖：交易日北京时间 ≥09:00 起
  60s tick 自动生成 morning/midday（盘后档挂 M1 管道完成信号）+ 后端以
  `app.ai.report.enabled=true`（默认）启动。
- **e2e-report.mjs 非 LLM 步骤（本机现已跑绿 ×2）**：7/7 PASS + [SKIP-LLM]×4
  → EXIT 0——未登录 401、登录链、报告 API 列表形状（空态 total=0）、404
  REPORT-NF safe() 回显、V26 订阅键 PUT/resolved 回读/fail-closed BOOL 400
  CFG-002/恢复默认 false、M3 notification 路由+渠道面可达、前端 /ai/daily 页
  200 text/html。SKIP 不计入 PASS，输出显式区分。
- **本机环境实测（相对 m4.5「本机无 Docker」口径的更新）**：本地 Docker 经
  WSL 可达（`wsl docker`，pgvector 55432 / redis 56379），且 TCP 2375 暴露使
  **Testcontainers 本机可用**（`DOCKER_HOST=tcp://localhost:2375`）——本票以
  此完成 infra 层失败复现与全 reactor 本地面（下条）。WSL 空闲息屏会停容器
  （redis/pgvector 随 daemon 停机），长跑需 keepalive 会话。
  8080 被一僵死实例占用（其 PG/Redis 随 WSL 停机失联后挂起；按约束未 kill）：
  验证后端以同 jar 起于 **8081**（离线参数 `--app.pipeline.enabled=false
  --app.poll.trading-hours-gate=false --app.poll.trading-day-probe=false` +
  `--app.ai.report.enabled=false` 保持非 LLM 步骤确定性；Flyway V24→V26 对
  备用库自动迁移成功；unauth 401 即健康证）。
- **CI#79（票05 commit 5e5d4d188，现 main HEAD）红——根因钉死、修法待授权**：
  `ReportSubscriptionConfigPersistenceTest` 2 例 `UnsatisfiedDependency`——
  `UserConfigValueRepository` 为普通 `@Repository` 类（JdbcTemplate 实现，非
  Spring Data 接口），`@DataJdbcTest` 不组件扫描 @Repository 类；先例
  `PipelineJobStoreTest` 对同类仓库用 `new PipelineJobStore(jdbc)` 手工构造。
  修法（一行，二选一）：`@Import({PersistenceConfig.class,
  UserConfigValueRepository.class})` 或同先例改手工构造。根因背景：票05 提交
  时「本机无 Docker」未跑 infra 容器套件，CI 首跑暴露；本票已在本地
  Testcontainers 复现同错（run#79 日志与本地栈帧一致）。**按票06 硬约束（不碰
  票01-05 产物）未代为修复**——授权后一行修复 + `wsl docker` 起库 + 推送看
  CI 转绿即补勾。除该 2 例外，CI#79 已跑模块（domain/app 等先于 infra 的分片）
  与本地全 reactor 面均绿（本条下方留证）。
- **全 reactor 本地面**（2026-09-10，DOCKER_HOST=tcp://localhost:2375，
  Testcontainers 全量；`JAVA_HOME="C:\Applications\Java\jdk-25" DOCKER_HOST=
  tcp://localhost:2375 ./mvnw test`）：domain **468/468** · infra **183/183**
  （以 `-Dtest='!ReportSubscriptionConfigPersistenceTest'` 排除上条已知红类后
  全绿；该类本体 = CI#79 同 2 例红，本地已复现）· app **228（1 skip = 真实 LLM
  冒烟 assumption 跳过，余额守卫预期行为）** · adapter **58/58** · start
  **223 全绿**（其中 PipelineFlowTest 首轮 4 例 JsonParse/timeout 假红为 WSL
  keepalive 间隙 Testcontainers 被杀的环境性损伤——隔离复跑 6/6 · 15.3s 绿，
  非代码回归）· testfix 绿。**除 CI#79 已知 2 例外全仓测试面绿**。
- **ADR-0008 复核（票06②）——零 dsa 运行时依赖，结论支持「remote 保留但不
  引入运行时」**：
  - `grep -rni "dsa" backend/ --include=pom.xml` 唯一命中为
    `stock-analysis-trading-infrastructure/pom.xml:21` 的 **XML 注释**
    （「出站 HTTP（fuyao/TickFlow/VT/DSA 客户端、推送 webhook 走 WebClient）」
    ——描述 WebClient 统一出口的注释，非依赖声明；无任何 `<artifactId>` 含 dsa）。
  - Java imports 断言 `grep -rnE "import .*\bdsa\b|daily_stock_analysis"
    backend/*/src/main/java` 唯一命中为 `ExpertPromptAssets.java:6` 的 javadoc
    **移植来源登记注释**（票02 F 节要求的引用路径留痕）——零运行时 import。
  - `git remote -v` 含 `dsa https://github.com/ZhuLinsen/daily_stock_analysis.git`
    ——remote 保留在档；`external/` 仅 tick-stock-panel，无 dsa subtree。
- 工单收口：票01 5801d28ca / 票02 f3fcafdc8 / 票03 fd9e2f427 / 票04
  0d2d74e9b / 票05 5e5d4d188 均已推送；票06 = 本提交（e2e 脚本 + 本文档 +
  ADR 复核留证）。「全 reactor 绿 + CI 绿」以修复后 CI 为准（见上条）。
