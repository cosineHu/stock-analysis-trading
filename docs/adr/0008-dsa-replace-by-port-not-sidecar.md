# DSA 日报以「资产移植 + AgentScope 编排」替代，不走 Python sidecar

M5「AI 多专家分析」要替代 daily_stock_analysis（DSA）的每日报告能力。与 mining 不同的裁决：**不采用 sidecar 直跑 DSA 原码**，而是移植其 prompt 与模板资产（templates/*.j2、analysis_context_pack_* 的组装语义），用 AgentScope Java 编排四专家（fan-out → 结构化输出 → fan-in 汇总）重写。

**Why**（ADR-0007 判据的辨析与延伸）：ADR-0007 的 sidecar 判据是「Python 原码有**运行时价值**」——mining 走 sidecar 是因为其 polars/嵌套验证引擎是难以移植的计算资产。DSA 相反：其价值集中在 **prompt 资产与模板**（静态文本，移植即得），运行时只是「组 prompt → 调 LLM → 渲染」，Java 侧已有更强的编排设施（AgentScope 结构化输出/流式/Redis 状态）与调度/推送/用户体系。为它维护一条独立 Python 依赖链（LLM SDK/数据采集器）是负资产。**判据登记**：Python 上游替代时，先分「运行时价值」与「资产价值」——资产类移植、运行时类 sidecar；两侧都弱则不替代。

**后果**：DSA 的数据采集面（tushare/baostock 采集器）不随迁——本仓数据面由 M1 provider 体系承接；DSA 上游 remote 保留（prompt 资产升级时仍可 checkpoint 跟随），但不再新增对其运行时的依赖；`DSA sidecar 退役评估`（路线图 M5 验收标准）以此 ADR 为结论——**评估完成，结论是「退役/不引入」而非「迁移到 sidecar」**。
