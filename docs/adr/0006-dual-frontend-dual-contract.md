# ADR-0006: 双前端策略与后端双返回风格

Status: Accepted
Date: 2026-09-06

## Context

TSP（最高优先级参考）自带成熟的桌面 Web 前端；同时移动端必须是一等公民（完整工作台体验，非轻量适配），未来还要 App 端（系统推送/生物识别）。把 vendor 前端改造成响应式会污染 subtree、破坏 checkpoint 合并语义。

## Decision

- **桌面端 = vendor TSP**：以 subtree 引入 `external/`，在树内持续本地修改（真 merge 语义）；不改造为响应式。
- **移动端 = 自研 workbench-mobile**：PWA 先行 → Capacitor 原生壳（M10）→ 应用商店分发；页面随里程碑增量交付。
- **后端双返回风格**，adapter 内分包隔离：
  - TSP 兼容端点：契约以 api-contract.md 为准，返回原生 JSON（vendor 前端零适配）；
  - 工作台/移动端新端点：返回 COLA Response 统一结构。
- 认证统一收敛到 Spring Security 过滤链：TSP 兼容端点同样走登录体系（替换其单密码模式），仅放行登录与静态资源。
- Agent 对话流采用 AG-UI 协议（agentscope agui starter，SSE）作为两前端共享的对话通道。

## Consequences

- 维护两套前端代码；vendor 树的每次 subtree pull 后跑 tsc，报错即契约破损（探测器，也是修复清单）。
- api-contract.md 成为 TSP 兼容端点的书面契约，后端改动必须先对契约。
- 移动端复用后端全部能力但走新端点族，不受 vendor 契约约束。
