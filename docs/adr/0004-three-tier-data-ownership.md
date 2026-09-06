# ADR-0004: 数据归属三分层存储

Status: Accepted
Date: 2026-09-06

## Context

三个参考项目均为单人自托管形态（偏好文件 + .env + 单库），本工程做多用户体系：市场数据与用户无关且体量大（全 A 日线 10 年 ≈ 1300 万行），用户数据必须关系化持久化，会话与 Agent 状态是易失热数据。单一存储无法同时满足三者。

## Decision

按归属分三层：

- **全局共享**：行情 Parquet（TSP 兼容布局）、enriched 指标、instruments、除权因子、财务 PIT、交易日历、内置策略/因子库 → Parquet + DuckDB，目录布局兼容 TSP；全局单例同步，所有用户只读共享，不进用户体系。
- **用户态**：账号、配置、自选、规则、密钥、会话元数据、审计等一切带 `user_id` 的数据 → PostgreSQL，Spring Data JDBC + Flyway 迁移。
- **会话/缓存**：登录态、AgentStateStore、行情内存缓存 → Redis。

配套决策：用户级大文件产物（报告/回测矩阵）落文件系统、DB 只存元数据与路径；全局行情轮询/指标计算/同步为全局单例虚拟线程任务，不随用户数放大；用户 key 仅用于用户触发的按需取数（全局管道只消费 SYSTEM key 池）；standalone profile（SQLite 同构降级）为设计意图、实现延后。

## Consequences

- 需运维两个存储引擎 + Redis；备份范围 = PostgreSQL + Parquet 目录 + 密钥主密钥（离线）。
- Parquet 体积需治理：分钟K/depth5 按保留窗口归档冷目录，DuckDB 仍可查。
- 全局管道与用户配额隔离，用户间不互抢数据源配额。
