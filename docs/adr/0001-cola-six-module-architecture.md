# ADR-0001: 后端采用 COLA 6.x 六模块架构

Status: Accepted
Date: 2026-09-06

## Context

量化交易智能工作台是多域系统（用户/数据/选股/监控/回测/AI Agent/上游同步），需要清晰的分层与依赖方向以支撑多 Agent 并行开发与长期演进。运行时为 JDK25 + Spring Boot 4.1.1，而 Maven Central 上的 COLA 5.0.0 仅支持 SB2 不可用；COLA 官方无 SB4 适配，由本工程使用者在本地仓库维护 `spring-boot-4` 分支（6.x-SNAPSHOT）并 install。COLA 采用 LGPL-2.1 许可。

## Decision

- 采用 `cola-archetype-web` 的六模块结构与依赖方向：`start → adapter → app ─┬→ infrastructure → domain → client`。
- base package 统一为 `com.cosine.stock`；`@SpringBootApplication` 的 scanBasePackages 需包含 `com.alibaba.cola`。
- 组件采用：dto、exception、catchlog-starter、domain-starter、extension-starter、statemachine；不启用 auth 与 common-starter。
- app 层按业务域分包（user/data/screener/backtest/monitor/notify/ai/integration/upstream），不按技术层分包。
- 已知技术债：COLA catchlog/extension 传递依赖 fastjson 1.2.83（EOL/CVE），二期替换。

## Consequences

- 依赖 COLA 6.x-SNAPSHOT 本地制品，直到上游合并 SB4 支持；升级需重新 install 并跑编译+上下文冒烟。
- LGPL-2.1 归属声明已记入 NOTICE；以依赖方式使用组件满足 LGPL 义务。
- 后备方案（若上游组件不可用）：仅内联 dto/exception 两个轻量组件，放弃 starter。
