# 勘察：AgentScope Java 多专家编排 API（M5 前置研究）

> 日期：2026-09-10 · 范围：M5「AI 多专家分析」所需的上游能力盘点
> 证据源：git remote `agentscope`（main = be41da404）、`dsa`（daily_stock_analysis，main = 089d9d26d），全部经 `git show` / `git grep` / `git ls-tree` 读取，未触碰工作树。
> 本仓现状：`backend/pom.xml` 锁 `io.agentscope:agentscope-bom:2.0.2`（tag 对应上游 commit a5d6213e），M0 已用 `agentscope-openai-spring-boot-starter` 装配 Model bean 走通 `/ai/ping`。

---

## 1. 多专家并行编排（fan-out/fan-in）：Reactor 组合式，无 Pipeline/MsgHub

**结论：上游 Java v2 没有编排原语**（v1 的 Pipeline/MsgHub 文档还在 `docs/v1/`，代码不在 v2 core）；官方编程模型 = **多个 Agent 实例 + Reactor `Mono`/`Flux` 组合**。并发安全语义由 `AgentBase` 的 **per-key 调用串行门**提供：

- `ReActAgent` 把 `callSerializationKey` 覆写为 `(userId, sessionId)` 槽位：**同 session 串行（FIFO）、不同 session 并行**，槽位在任何终态（complete/error/cancel）释放，失败/取消不会堵死队列。
- 类级 javadoc 的"单实例一次一个 call"是陈旧描述；实际实现见 `callGates`。

关键证据（`agentscope/main:` 前缀省略，下同）：

```
agentscope-core/src/main/java/io/agentscope/core/agent/AgentBase.java:110-113
  * key run one-at-a-time (FIFO) while different keys run concurrently.
  private final ConcurrentHashMap<Object, Mono<Void>> callGates = new ConcurrentHashMap<>();
```

```
agentscope-core/src/main/java/io/agentscope/core/ReActAgent.java:523-531（2.0.2 同款，a5d6213e:…ReActAgent.java:523）
  protected Object callSerializationKey(RuntimeContext rc) {
      // Serialize calls per (userId, sessionId) slot: same-session calls … one-at-a-time;
      // distinct sessions run in parallel.
```

官方并行示例（`Mono.zip` 两用户并发打同一 agent 的不同 session）：

```
agentscope-examples/documentation/.../harness/context/ContextStatePersistenceExample.java:42-43,81-85
  * Concurrent calls — two different users' calls run in parallel via Mono.zip().
  var results = Mono.zip(aliceCall, bobCall).block();
```

**四专家正确姿势**（对本仓 M5 的推论）：
- 四个专家 = 四个 `ReActAgent` 实例（各自 sysPrompt，`Model`/`AgentStateStore` 共享——javadoc 明确三者可跨实例共享，`Toolkit` 作为模板被 `build()` 深拷贝）：
  `agentscope-core/.../ReActAgent.java`（"Thread Safety" 段，main L198-204）。
- fan-out：每专家 `agent.call(ctxMsg, ExpertOpinion.class, rc)` 得 `Mono<Msg>`，`Mono.zip(m1..m4)` 并行汇合。**异常隔离必须自己做**：`Mono.zip` 任一 error 即 fail-fast 并取消其余流——每条 expert Mono 先 `.onErrorResume(e -> degradedOpinion(expertName, e))` 兜底成降级意见，再 zip；DSA 的"降级阶段 + 分区回退"语义同构（见 §7）。
- 也可用"单实例 + 每专家独立 `RuntimeContext`（不同 sessionId）"省实例，但四专家 prompt 不同，四实例更直白，与 INTEGRATION-PLAN §4.3A 的 `AnalysisOrchestrateExe` 草案一致。
- 并发度仅 4，无需 `flatMap` concurrency 参数；如未来扩到 N 专家（策略 YAML 注入），用 `Flux.fromIterable(experts).flatMap(f -> ..., concurrency)` 同理。
- fan-in：zip 后由 decision 专家（或纯 Java 聚合）合成 `AnalysisReport`。

## 2. 结构化输出：POJO/record + JSON Schema，generate_response 工具回退

**结论：`call(msg, Class<T>)` 一行接线；schema 由 `JsonSchemaUtils`（victools）从 Java 类反射生成（字段 + Jackson/`@ToolParam` 注解），模型不支持原生 `response_format` 时自动回退到注入合成工具 `generate_response`。**

- schema 定义：普通 Java 类（公开字段，示例均为 POJO 非 record；record 亦走同一条 Jackson 反射路径）：

```
agentscope-examples/documentation/.../structuredoutput/StructuredOutputExample.java:327-336
  public static class ProductRequirements {
      public String productType; public String brand;
      public Integer minRam; public Double maxBudget;
      public List<String> features; public ProductRequirements() {}
  }
  // 接线：Msg msg = agent.call(userMsg, ProductRequirements.class).block();
  //       ProductRequirements r = msg.getStructuredData(ProductRequirements.class);
```

- 注解支持与默认必填语义：`@ToolParam(description/required)`、`@JsonProperty(required)`、`@JsonPropertyDescription`、`@JsonClassDescription`，默认字段非必填（`agentscope-core/.../util/JsonSchemaUtils.java:39-49,60`）。
- 双通道选择与回退：

```
agentscope-core/.../ReActAgent.java:1253-1275（main）
  boolean useNative = hasTools ? model.supportsNativeStructuredOutputWithTools()
                               : model.supportsNativeStructuredOutput();
  if (useNative) { return doNativeStructuredCall(msgs, jsonSchema)
        .onErrorResume(e -> doFallbackStructuredCall(msgs, jsonSchema)); }
```

- 回退路径 = 注入合成工具 `generate_response`（`ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME`，L222）+ 强制手段 `StructuredOutputReminder` 枚举：`TOOL_CHOICE`（默认，首轮自由用业务工具，未调用则下一轮 `tool_choice` 强制）/ `PROMPT`（旧式注入提醒重试）（`agentscope-core/.../model/StructuredOutputReminder.java:16-44`；回退说明 `StructuredOutputFallbackExample.java:29-34`，引用 issue #1722）。
- 生成失败的可观测行为：模型到 maxIters 仍未调用工具 → 收到 `ExceedMaxItersEvent`，`Msg.getStructuredData` 抛 `IllegalStateException`（`message/Msg.java:431-437`，要求先 `hasStructuredData()` 判断）。**无自动重试**，专家级 onErrorResume 兜底（§1）+ 重试一次是我们自己的策略。
- 与 ReAct 循环兼容：`supportsNativeStructuredOutputWithTools()` 区分"带工具时 response_format 是否仍走工具"，不兼容则强制走工具路径（`model/Model.java:31-56`）；流式版 `agent.stream(msg, StreamOptions, Class)` 末事件取 structured data（`StructuredOutputExample.java:239-249`）。测试基线：`agentscope-core/src/test/.../ReActAgentStructuredOutputTest.java`（工具路径/自动回退/usage 保留等 8 例）。

## 3. Redis 状态扩展：session 级 AgentState 持久化，可挂 Lettuce/自写 adapter

**结论：`agentscope-extensions-redis` 提供四件套**：`RedisAgentStateStore`（核心：按 `(userId, sessionId)` 持久化 `AgentState`，含 versioning 支持）、`RedisDistributedStore`（Harness 一站式：state + workspace KV + sandbox 快照/并发锁，仅 Jedis）、`RedisStore`/`RedisSnapshotSpec`/`RedisSandboxExecutionGuard`。

- 能持久化什么：**agent 会话状态**（记忆/上下文/权限上下文等 `State` 对象，JSON 序列化），键结构 `{prefix}{sessionId}:{stateKey}`（String）、`:list`（List）、`:_keys`（Set 索引）：

```
agentscope-extensions/agentscope-extensions-redis/.../state/RedisAgentStateStore.java:53-56,178,213-218
  public class RedisAgentStateStore implements AgentStateStore {
      public boolean supportsVersioning();
      public void save(String userId, String sessionId, String key, State value);
      public long saveIfVersion(...);   // main 新增 CAS；2.0.2 无
```

- API 形状：`RedisAgentStateStore.builder().keyPrefix("…").lettuceClient(io.lettuce.core.RedisClient | lettuceClusterClient | jedisClient | redissonClient | clientAdapter(adapter)).build()`（同文件 L523-554）；另有 `listSessionIds / delete / clearAllSessions / close`。
- **与本仓 Spring Data Redis（Lettuce）共用连接**：adapter 接受的是裸 `io.lettuce.core.RedisClient`，拿不到 Spring Session 的 `LettuceConnectionFactory` 内部客户端。两条路：① 从同一 `spring.data.redis` URI 另建一个 `RedisClient`（连接数翻倍，量级无害）；② **实现 `RedisClientAdapter`**——接口就是 11 个同步 String/Set/List 方法 + `evalScript`，用 `StringRedisTemplate` 一比一映射，走 Spring 连接池（`state/RedisClientAdapter.java:29-140`）。推荐 ②，零新增客户端栈。
- 是否适合「日报任务状态跨重启」：**状态本身跨重启没问题**（全部落 Redis），但两点保留：a) session 键**无 TTL/过期机制**（仅 sandbox guard 用 TTL），跨日上下文要自定清理策略（`delete`/`clearAllSessions`）；b) 它是**会话状态库不是任务队列**——日报任务的 run 状态机（触发时间/阶段/产物指针）语义上属于本仓 reports/ai_usage_logs 域，建议任务状态仍用本仓自有 RedisTemplate/Postgres，RedisAgentStateStore 只承载"专家跨日记忆"。
- 版本注记：`supportsVersioning/saveIfVersion` 与 `RedisStateVersionSupport` 是 main 新增（2.0.2 无，见 §6）——多进程部署（定时任务若多副本）时 2.0.2 的保存是 last-writer-wins。

## 4. 流式输出：`streamEvents(...) -> Flux<AgentEvent>`，31 型生命周期事件

**结论：M5/M6 统一用 `streamEvents`；事件类型化、可 instanceof 取载荷；`Flux` 原生背压/取消；旧 `stream(List, StreamOptions, RuntimeContext)` 已 @deprecated for removal。**

```
agentscope-core/.../ReActAgent.java:1113-1172（main；2.0.2 L917-976 同款）
  public Flux<AgentEvent> streamEvents(List<Msg> msgs)
  public Flux<AgentEvent> streamEvents(Msg msg, RuntimeContext context)   // 共 6 个重载
```

- 事件序列（官方注释，`examples/documentation/.../streaming/AgentEventStreamExample.java:35-51`）：
  `AGENT_START → MODEL_CALL_START → TEXT_BLOCK_START/DELTA*/END → MODEL_CALL_END(带 usage) → AGENT_END`；带工具时插 `TOOL_CALL_*/TOOL_RESULT_*`。
- 事件类型全集：`event/AgentEventType.java`（31 值：TEXT/THINKING/DATA/TOOL_CALL/TOOL_RESULT/REQUIRE_USER_CONFIRM/EXCEED_MAX_ITERS/CUSTOM…）；`ModelCallEndEvent.getUsage()` 返回 `ChatUsage`（token 计量事件化，§5）。
- 背压/取消：就是 Reactor 语义——Controller 侧 `TEXT_EVENT_STREAM` 直返 `Flux`；上游慢由 SSE 协议反压；客户端断开即 `dispose()` 取消整个 agent 循环（interrupt 另有按 `(userId, sessionId)` 的 `interrupt(userId, sessionId)` API，`ReActAgent.java:955-963`）。
- 结构化输出同样可流式（§2）；新增中间件 `final answer filter`（commit bb0f796cf，main-only）可过滤中间轮文本只留最终答案，M6 工作台升级后可用。
- HITL 事件（`RequireUserConfirmEvent`）即 INTEGRATION-PLAN §3.4 的权限确认流，M5 不用、M6 复用同一管道。

## 5. 模型配置：三参注入 + 单例 Model 共享 + ChatUsage 用量

**结论：`OpenAIChatModel.builder().apiKey(..).baseUrl(..).modelName(..).stream(true)` 正好对应本仓 `.env` 三变量；`Model` 是无状态接口（每次调用独立 `stream(...)`），四专家安全共享同一 bean；token 用量在 `MODEL_CALL_END` 事件与结构化结果 Msg 上都有。**

```
agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai/.../OpenAIChatModel.java:226-291
  public static class Builder { apiKey(String); modelName(String);
      stream(boolean); baseUrl(String); endpointPath(String); formatter(...); ... }
```

- 本仓现状（`backend/start/src/main/resources/application.yaml:17-24`）：`agentscope.openai.{api-key,base-url,model-name,stream}` ← `AI_API_KEY/AI_BASE_URL/AI_MODEL_NAME`，starter 的 `OpenAIAutoConfiguration`（`@ConditionalOnProperty(agentscope.model.provider=openai)`）产单个 `Model` bean，支持 `OpenAIChatModelBuilderCustomizer` 二次加工。**多专家共用一个 Model 实例即可**；若未来按 purpose 分流（用户 key/系统池），在 `AgentFactory` 里按配置 new 多个 builder——Model 创建廉价，无连接池负担之说见 javadoc"Model/Toolkit/AgentStateStore safe to share"。
- compat 体系：同模块 `compat/{deepseek,kimi,glm,minimax}/` 各有 Formatter+ModelProvider（INTEGRATION-PLAN §4.1 的说法得到证实）。
- 用量统计（§10.7 可信度披露的计量基础）：

```
agentscope-core/.../model/ChatUsage.java:75-115
  getInputTokens() / getOutputTokens() / getCachedTokens() / getTotalTokens() / getTime()
```

  获取路径两条：① 事件流订阅 `ModelCallEndEvent.getUsage()`（`event/ModelCallEndEvent.java:25-55`）逐轮累计；② 结构化输出 `call(msg, Class)` 返回的 Msg 已合并**整轮聚合 usage**（`ReActAgent.java:1365-1370` `collectAggregatedUsage` + `mergeCollectedMetadata`；2.0.2 已含，测试 `testStructuredOutputPreservesChatUsage` 在 a5d6213e L353）。落 `ai_usage_logs` 建议 ② 为主、流式场景 ①。

## 6. 版本差异：锁 2.0.2 够 M5 主干，但有一个并发隐患 + 缺状态版本化

**比对基准**：本仓锁 `agentscope-bom:2.0.2` = 上游 tag `v2.0.2`（commit a5d6213e，`git tag` 未 fetch，经 `git ls-remote --tags agentscope` 确认后用 SHA 直读）；上游 `release/2.0.3` 分支领先 2.0.2 共 46 commits，`main` 领先 52 commits（其中 6 个在 2.0.3 之后）。

**M5 关键 API 在 2.0.2 全部已存在**（`git ls-tree a5d6213e -- <path>` 核对）：`call(msg, Class, RuntimeContext)`、`streamEvents(6 重载)`、`StructuredOutputReminder`、`RedisAgentStateStore`（含 lettuce/redisson 子包）、`ChatUsage/ModelCallEndEvent`、per-session `callGates` 串行门、结构化输出聚合 usage。

**2.0.2 缺、且与本仓相关的差异**：

| 项 | commit | 2.0.2 | 2.0.3 | main | M5 影响 |
|---|---|---|---|---|---|
| `JsonSchemaUtils` 并发生成加锁（#2796） | 6ba5fefe0 | ✗ 无锁 | ✗（不在 2.0.3） | ✓ | **高**：fan-out 四专家并发结构化输出会踩共享 victools SchemaGenerator（其 javadoc 自认非线程安全） |
| 状态版本化 `VersionedState/ConflictPolicy/saveIfVersion` | main 线 | ✗ | ✗ | ✓ | 中：多副本部署时 Redis 保存 last-writer-wins；单副本无感 |
| 修 SSE 背压阻塞（#2963） | 73da66c4e | ✗ | ✓ | ✓ | 低（M5）/中（M6 流式） |
| 结构化输出 usage 保留回归修复（#2966） | 8042fc955 | ✓ 已有 | ✓ | ✓ | 无（2.0.2 已含） |
| `agentscope-service` 新模块（#3080） | be41da404 | ✗ | ✗ | ✓ | 无（托管服务形态，不采用） |
| ReAct final-answer 过滤中间件（#2926） | bb0f796cf | ✗ | ✗ | ✓ | M6 再说 |

**建议**：M5 开工前升 **BOM 2.0.3**（46 个 commit 全是修复面，API 零破坏风险低），随后月度 checkpoint 吸收 main（为拿 #2796 schema 锁）。若暂不升级，**必须**在编排层规避并发 schema 生成：应用启动时串行预热四个专家的 `JsonSchemaUtils.generateSchemaFromClass(ExpertOpinion.class)`（或自定义 schema 预生成缓存传入 `call(msgs, JsonNode, ctx)` 重载），并把该约束写进代码注释。升级风险点：`agentscope-extensions-mysql → jdbc` 模块改名（7b8ab2aff，本仓未用，无影响）；openai-java 4.28→4.52 依赖抬升（f96cdc70b，main 才有，2.0.3 不含）。

## 7. DSA 退役评估输入：固定角色链 + 可插拔技能批，调度器语义值得抄

**结论：DSA 的"多专家"是两层混合**——固定角色链（technical/intel/risk/decision，portfolio 可选，硬编码于 `src/agent/agents/`）+ **可插拔技能专家**（`SkillRouter.select_skills(ctx, max_count=…)` 每次按上下文动态选 ≤N 个 SkillAgent）。对本仓：四专家 = 固定角色层的移植（prompt 资产层可插拔，代码结构固定），与 INTEGRATION-PLAN §4.3A 一致。

- fan-out 调度器（值得移植的语义）：

```
dsa/main:src/agent/orchestrator.py:858-890
  scheduler = AgentSkillScheduler(
      max_concurrency=self._get_skill_concurrency(),
      timeout_per_skill=timeout_per_skill)      # 批内预算切片 + 每技能超时
  batch = scheduler.run(agents, ctx, self._run_stage_agent, progress_callback=...)
```

  产 `SkillBatchResult.stage_results`（每阶段独立 status/duration），**单技能超时/失败记为 degraded stage 不中断整批**；预算耗尽走 `_apply_partition_fallback`（`orchestrator.py:1042`）用已有部分意见继续。
- fan-in：`_partition_skill_opinions` / `_aggregate_skill_opinions`（`orchestrator.py:921-1003`）归并意见 → `decision_agent`（`agents/decision_agent.py`，`build_user_message` 汇聚全部意见，`post_process` 产 `AgentOpinion`）；**分歧显式化**：`disagreement.py: build_agent_disagreement_summary()` 生成专家分歧摘要与冲突类型，供 decision 提示词引用——M5 的 decision 汇总 prompt 应移植此设计。
- **M5 替代面**：`src/agent/`（agents/orchestrator/executor/factory/disagreement）、`src/llm/`、模板渲染 `src/formatters.py` + `templates/*.j2`、prompt/策略 YAML 资产。
- **仍需保留面（数据采集）**：`src/data_provider/`（行情/新闻/舆情数据源适配——本仓对应 fuyao 聚合域 + provider，事实上已由 M2-M4 的数据底座替代，DSA 侧仅剩 prompt 引用的字段口径可对照）、`src/scheduler.py` 的三时段触发时刻表可对照 §10.2 校准（盘前 09:00/午盘 11:35/盘后 15:30）。 retiring 判据：M5 验收"每日报告可用"后，DSA sidecar 无剩余独占能力即退役。

---

## M5 落地建议

1. **四专家编排结构**（`app/ai/AnalysisOrchestrateExe`）：
   - `AgentFactory` 启动时构建 4 个 `ReActAgent`（technical/intel/risk/specialist，各 sysPrompt；共享单一 `Model` bean 与 `AgentStateStore`，各自独立 `Toolkit`）；
   - fan-out：每专家 `agent.call(ctxMsg, ExpertOpinion.class, rc).timeout(perExpert).onErrorResume(e -> degraded(...))`，再 `Mono.zip` 四路；per-expert timeout 建议参照 DSA 批内预算切片语义；
   - fan-in：Java 侧拼分歧摘要（移植 `build_agent_disagreement_summary` 思路）→ decision 专家 `call(..., AnalysisReport.class)` → Thymeleaf 渲染；
   - 全程 `ModelCallEndEvent`/Msg usage 采样写 `ai_usage_logs`，报告附 §10.7 五元组。
2. **结构化输出 schema 策略**：普通 POJO + 公开字段（示例即此形态，record 可用但以官方示例为准）；字段描述用 `@ToolParam(description)/@JsonPropertyDescription`（报告评分维度、置信度字段务必写约束进 description）；`StructuredOutputReminder` 保持默认 `TOOL_CHOICE`；每专家 `onErrorResume` 里判 `hasStructuredData()` 失败 → 一次重试 → 仍失败落降级意见并在披露区标注该专家缺失。
3. **Redis 扩展取舍**：M5 引入 `agentscope-extensions-redis` 仅为专家跨日记忆（`RedisAgentStateStore` + keyPrefix `quant:agentscope:session:`）；**不**用它管日报任务状态（归 reports/ai_usage_logs 域）；连接经自定义 `RedisClientAdapter(StringRedisTemplate)` 复用 Spring Data Redis 池。会话无 TTL，需配月度清理任务。
4. **版本动作**：升 BOM **2.0.2 → 2.0.3**（低风险修复集），并在 M5 内验证 fan-out 并发结构化输出——若停留 2.0.2/2.0.3（均无 #2796），**必须串行预热 schema**（启动期对每个输出类调用一次 `generateSchemaFromClass`）或直接以月度 checkpoint 吸收 main 后解锁真并发 schema 生成。

## 引用抽查（写入后核对）

`git cat-file -e` 通过：`agentscope/main:agentscope-core/src/main/java/io/agentscope/core/agent/AgentBase.java`、`.../ReActAgent.java`、`.../util/JsonSchemaUtils.java`、`agentscope-extensions/agentscope-extensions-redis/src/main/java/io/agentscope/extensions/redis/state/RedisAgentStateStore.java`、`agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai/src/main/java/io/agentscope/extensions/model/openai/OpenAIChatModel.java`、`agentscope-examples/documentation/src/main/java/io/agentscope/examples/documentation2/structuredoutput/StructuredOutputExample.java`
