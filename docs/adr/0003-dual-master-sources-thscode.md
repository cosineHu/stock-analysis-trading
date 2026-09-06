# ADR-0003: 双主源 TickFlow + fuyao 与 thscode 数据规范

Status: Accepted
Date: 2026-09-06

## Context

原设计以 TickFlow 为唯一主源；引入同花顺官方 fuyao（Financial-API）后形成双主源格局：fuyao 独有估值/THS 指数/竞价/热榜/涨停池/异动原因/基金/全市场 dump（冷启动 3 次下载替代 5000+ 次逐只调用），与 TickFlow 互备日K/快照/复权/财务，TickFlow 独有分钟K/depth5。两源在标的标识、Parquet 列 Schema、复权事件口径上互不一致，且 fuyao 有独特的限流与错误码语义（无公开 QPS、要求批量优先）。若不在存储前统一，落库即埋雷。

## Decision

- **能力路由矩阵**：三区（fuyao 独有 / 互备 / TickFlow 独有）决定每类数据的 provider 选择；矩阵随 §9.7-C 数据源配置管理。
- **canonical 标识 = thscode**（`600519.SH`，THS 指数 `.TI` 自然兼容）：instruments 维表维护 TSP symbol ↔ thscode 映射；存储、API、前端全线统一 thscode。
- **Normalizer 规范化层**：所有 provider 产出经 Normalizer 转内部 schema 后才可落盘；时间戳归交易日、手/股单位换算、null=未披露语义保留不补零；读侧保持 TSP 兼容 Parquet 布局（14 基础列 + `date=` 分区）。
- **双源复权事件合并**：事件并集 + 来源标记落盘；前复权因子以 fuyao 口径（含配股 ratio/price）为主推导、TickFlow 校验；逐标的差异超阈值（默认 0.1%，可配）告警人工裁定，作为日常数据质量闸门。
- **契约陷阱固化进 FuyaoClient**：时间参数毫秒/日期两种形态不可混用；limit/offset 与 page/size 两种分页模型不可混用；null 禁止补零；dump 预签名 URL ~5 分钟即取即用；快照 timestamp 是数据就绪时间，仅作新鲜度判断。
- **限速双口径**：TickFlow rpm×batch 档位表；fuyao 动态限流、批量优先、禁拆散高并发。错误码策略：4001 指数退避 ≤3 次；1xxx/2xxx 调用方错误不重试；3002 数据未就绪禁止补零。
- 盘后质量校验指标（日K 缺失率/双源差异率/异常值）入可观测体系，阈值可配。

## Consequences

- 所有下游（指标/选股/回测/Agent 工具）只见 thscode 与归一 schema，两源差异被隔离在 provider + Normalizer 内。
- 复权双基准对拍产生告警运营成本，需人工裁定流程。
- 分钟K 与 depth5 依赖 TickFlow；若上游不可用，该两类数据降级不可得（不模拟）。
