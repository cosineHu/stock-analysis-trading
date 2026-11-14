# M6 研究 Agent — Deviations（偏差与决策记录）

> 2026-09-10 · M6「ReAct 研究 Agent」六票收口。规格基线 `.scratch/m6-research-agent/spec.md`（grilling Q1–Q9 全按推荐锁定）。本文只记实现与 spec/上游契约的偏差、及关键落地方言。

## A. API 形状为自定义工作台面（非 TSP 对齐）

`/api/ai/research/*` 为自研形状：vendored TSP 无研究 Agent 对话页可对齐（ unlike mining/quote 族）。事件命名走小写惯例（`text_delta/tool_call/tool_result_delta/confirm_required/done/error`），错误码 AGENT-xxx（票 M6-01 注册表模式：AGENT-NF → 404 已登记）。会话归属谓词与 mining run 同款：跨用户/不存在同 404 不泄露存在性。

## B. 研究模型为自建 stream(true) 实例（与 M5 expertModel 分离）

M5 `expertModel` bean 是 `stream(false)`——结构化输出走非流式 JSON（ExpertAnalyst 依赖）。研究会话需要 `TEXT_BLOCK_DELTA` 逐字流式，故 `ResearchAgentFactory` 自建 `OpenAIChatModel(stream(true))`，进程内单例跨会话共享（agentscope「Model 无状态可共享」）。env 三变量同源（AI_API_KEY/AI_BASE_URL/AI_MODEL_NAME），`ModelFactory.isConfigured` 提为 public 复用。三变量缺失 → create 会话 fail-closed 400 AGENT-LLM（AiPingQryExe 引导口径）。

**用户级 AI 配置未入 M6**：spec Q3 的「用户配置的 AI 配置优先」仅对 fuyao 密钥落地（user_secrets 优先 → SYSTEM 池回退 + key_source 标识）；LLM 侧沿 M5 系统池口径（DeepSeek env）。用户级 LLM 路由归 M8 角色库时一并评估。

## C. 会话运行时生命周期（spec Q7 的落地方言）

「AgentScope 侧 InMemory state」具体化为：**每会话一个 ReActAgent + Toolkit**（`ResearchSessionRegistry`，TTL 30min 惰性清扫，busy 不扫），**PG 是会话产物单一事实源**——每轮把 `agent_messages` 全量历史作为 `List<Msg>` 传入 `streamEvents`，进程重启后运行时重建、对话上下文无缝（无 Redis 状态依赖）。轮次在虚拟线程执行，同会话 CAS 互斥（AGENT-STATE）。属主 userId/username 在发起时固化进轮次上下文（虚拟线程无 SecurityContext——工具面内部自行桥接 SecurityContext，usage 落库用固化值）。

## D. run card 深链数据面：tool_result_delta 增量透传

SSE 除透传 `tool_call/tool_result` 外增发 `tool_result_delta`（工具结果文本增量）。前端按 toolCallId 累计：`run_backtest` 的结果 JSON（`{run_id, status, stats:{...}}`）解析后渲染卡片并深链 Backtest 页 `?run={run_id}`；解析失败回退原始文本折叠。服务端 tool_calls jsonb 另存 `args`（2KB 截断）供历史回看。

## E. HITL 确认回传（2026-11-14 补全，checkpoint §十九）

**管道已从空载补全为闭环**：`RequireUserConfirmEvent` → SSE `confirm_required`（载荷含 `reply_id` + `tool_calls`，registry 登记 `PendingConfirm`）→ 前端确认/拒绝按钮 → **POST `/api/ai/research/sessions/{id}/confirm` `{reply_id, approve}`**（新）→ 决策续轮。续轮语义（agentscope 2.0.2 无 stateStore——传入 history 即记忆）：把 reply-id 元数据（`agentscope_confirm_request_reply_id`）与挂起的 ToolUseBlock 原对象装回最后一条 assistant 消息、决策以 `ConfirmResult` 列表元数据（`agentscope_confirm_results`）随一条补充 user 消息入列，agent 校验通过后执行已批准调用 / 拒绝未批准调用。未知/过期 replyId、运行时缺席 → 404 AGENT-NF（assistant 确认卡同语义）；并发轮次 → 400 AGENT-STATE。挂起确认随运行时 TTL 一同过期。M6 工具仍全只读（无真实触发场景）——回传面就绪，未来下单类工具标 require-approval 即触发。真实触发链走 e2e LLM 守卫分支（本地无 LLM/ASK 工具，FlowTest 覆盖无 LLM 依赖面：参数 400 / 未知 404）。

## F. fuyao MCP 真实调用留证状态

官方托管 MCP 契约经线上 `docs/mcp/overview` + `llms-full.txt` 核对：`/mcp/{a-share,a-share-index,fund,meta}`，streamable HTTP，`X-api-key`，55 工具（21+4+28+2）。`FuyaoMcpGatewayTest.realMcpRegistrationAndMetaDisambiguation`（注册数 + meta 消歧「贵州茅台」→600519）为 `@EnabledIfEnvironmentVariable FUYAO_API_KEY` 守卫——**本机未配置该 key，留证待 key 就位后补跑**（单测自动启用，或 e2e 环节挂真实 key）。无 key 时 gateway 降级为空注册（registered=false），Agent 仅持自研工具继续可用。

## G. 用户名格式护栏（e2e 踩坑记录）

注册用户名限 `3-32 位字母数字下划线`（AUTH-006），e2e 脚本首版用连字符被拒。脚本用户名模板 `e2e_research_<epoch%100000>`。

## H. usage 计量口径

每轮 `ModelCallEndEvent.getUsage()` 逐模型调用累计（prompt/completion/total），轮次墙钟为 latency_ms；`ai_usage_logs.purpose='research'`。同时冗余落 `agent_messages.total_tokens`（页脚显示直读会话面，不必查流水表）。

## I. 验证面

- 全 reactor 8 模块 SUCCESS（14.5 min，含 Testcontainers 套件）；
- app：ResearchToolsTest 9 + FuyaoMcpGatewayTest 7（1 守卫跳过）+ ResearchSessionRegistryTest 4；start：ResearchSessionFlowTest 5（无 LLM 面：401/AGENT-001/AGENT-LLM/404/列表形状）；
- `node scripts/dev/e2e-research.mjs` 真实 LLM 分支 **PASS 12/12 ×2**（DeepSeek deepseek-flash；SSE 事件链 585/511 帧、工具真实调用取回 600519.SH 真实 enriched 行情、历史回放、usage 计量一致）；无 key 环境自动降级 SKIP-LLM 分支（非 LLM 断言 7 项）。

## J. vibe-trading MCP 挂载（2026-11-14 补票，checkpoint §二十）

spec 时刻砍掉（§spec「不挂 vibe-trading-mcp……独立小票归 M8 前后」）但从未补票的 M6 验收半边现已补全：`VibeMcpGateway`（`VibeMcpGatewayTest` 降级单测）+ 工厂第二注册源。**与 fuyao 网关的两点差异**：① 本地 sidecar 无鉴权（无 X-api-key/密钥解析链）；② SSE 传输（`McpClientBuilder.sseTransport`）对应 upstream-lock 的 `rest+sse://127.0.0.1:8899` 集成口径。**工具清单零本地枚举**（零编造纪律）：连上后经 MCP listTools 动态发现，schema 以服务端为准；挂载的工具照常进 permissionContext ALLOW 名单。端点不可达（sidecar 未启动/重启中）→ 降级空注册（`registered=false`），Agent 仅持自研 + fuyao 工具继续可用。配置 `app.ai.research.vibe-mcp.url` / `connect-timeout-seconds`（默认 5s，本地 sidecar 快速失败）；FlowTest hermetic 指不可路由地址同 fuyao。真实 sidecar 注册留证待部署环境（fuyao §F 同款先例）。
