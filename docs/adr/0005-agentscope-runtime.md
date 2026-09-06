# ADR-0005: LLM 运行时采用 AgentScope Java（BOM 锁定 + 每请求工厂）

Status: Accepted
Date: 2026-09-06

## Context

智能体框架选型确定 AgentScope Java：core/harness 零 Spring 依赖，提供 ReActAgent/HarnessAgent、@Tool 注解工具、类型化流式事件（31 种）、结构化输出、MCP 客户端注册、HITL 权限与 RedisAgentStateStore；上游迭代极快（2.0.0→2.0.2 仅三周）。运行时约束：**单个 Agent 实例同一时刻只允许一个 call()**（javadoc 明确），Web 并发场景不能共享单例。

## Decision

- 依赖：`agentscope-bom`（版本锁定 2.0.2）import 于 spring-boot-dependencies 之后收敛 reactor 等公共依赖；模型走 `agentscope-openai-spring-boot-starter`（OpenAI 兼容端点，compat 体系内置 DeepSeek/Kimi/GLM/MiniMax）；状态用 `agentscope-extensions-redis`（RedisAgentStateStore，复用现有 Redis）。
- 并发模型：app 层 `AgentFactory` **每请求构建 Agent 实例**（Model/AgentStateStore/Toolkit 可共享）；规避单实例串行限制（官方示例同款模式）。
- 流式：`streamEvents()` 返回 `Flux<AgentEvent>`，adapter 直接以 SSE 透出；结构化输出用于多专家 fan-out 汇合。
- Key 归属：Toolkit/Model 每请求按用户配置构建——用户密钥优先，未配置回退 SYSTEM 池（Toolkit 构建时深拷贝支持该模式）。
- 升级节奏：月度 checkpoint，验证 = 编译 + Agent 冒烟（/ai/ping）。
- 可选组件按需启用：harness 的 Bash 工具（tree-sitter native 库）默认不启用。

## Consequences

- 版本漂移风险由 BOM 锁定 + 月度节奏控制；升级可能引入行为变化，冒烟是唯一闸门，需要稳定。
- 每请求实例化有轻微开销，可接受（Agent 构建轻量，Model/Toolkit 复用）。
- HITL（require-approval）能力为未来下单类工具预留，本期只读工具全放行。
