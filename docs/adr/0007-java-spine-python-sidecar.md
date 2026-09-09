# ADR-0007: Java 主干移植 + 受管 Python sidecar 双轨执行

Status: Accepted
Date: 2026-09-08

## Context

上游 TSP 的回测/因子/挖掘栈深度绑定 numpy + polars + numba + scipy（Python 原生科学计算生态），且迭代活跃（日均 ~9 commits）。全量手工移植到 Java 是一次性大成本 + 永久性回移植税（port-trace/upstream-sync 每次上游演进都要人工重移植）；但另一方面，与本项目域致密集成的组件（策略信号、enriched 面板、SSE、per-user 任务）用跨语言边界串联反而比原生 Java 更复杂。用户裁定（M4 grilling Q11）：为后续迭代、维护与扩展性，支持在 Spring Boot 应用中运行 Python 代码。技术事实：JVM 内嵌方案不可行——GraalPy 无法运行 numba（LLVM JIT），jep（JNI 嵌 CPython）在 Windows + JDK25 下脆弱且受 GIL 约束；现实形态是受管 sidecar 进程，且 TSP 自身 worker.py（spawn 子进程 + 事件队列 + RSS 峰值采样 + cancel_event）已验证该范式。

## Decision

双轨执行模型：

1. **Java 主干**：与本项目域致密集成、核心相对稳定的组件原生 Java 移植——回测引擎（matrix 双路径）、因子平台核心（DSL/注册表/IC 检验）、指标流水线。M4 工单 01–10 按此交付，不改道。
2. **受管 Python sidecar**：Spring 管理的 Python worker 进程（spawn + NDJSON 任务协议 + RSS 采样 + cancel，语义对齐 TSP worker.py），作为正式的 Python 执行面——
   - **内置组件**：Python 原生/高变动的角落直接跑 TSP Python 原码，首个应用点为 **M4.5 mining**（放弃移植、原码执行，上游迭代自动跟随）；scipy 重统计（stats_v2 类）若移植缠斗可作逃生舱转 sidecar。
   - **用户自定义**：未来用户自定义的 Python 因子/策略（csg_* Python 面）经同一 sidecar 执行——内置与自定义共用同一执行机制，不另建通道。
3. 判据（何时进哪条轨）：集成致密度高且核心稳定 → Java 移植；Python 生态强绑定（numba/scipy/polars 原生语义）或上游高变动或属用户代码执行面 → sidecar。

## Consequences

- **安全硬约束**：用户自定义代码经 sidecar 执行等同任意代码执行——sidecar 必须按作业进程隔离（一作业一进程）、资源上限（RSS/时长）、环境变量不含任何密钥、网络策略收紧；该约束为 M4.5+ 对应工单的验收项，非可选。
- 部署制品需钉住 Python 环境（版本 + 依赖 lock），Windows 开发机与 docker-compose 两条交付面都要覆盖。
- sidecar 边界处存在面板/矩阵序列化成本；跨边界的组件选择需把该成本计入（主干组件不为此改道）。
- port-trace 税只在 Java 主干轨支付；sidecar 轨的上游跟随成本 = checkpoint 升级时重跑冒烟。
- 若 M4.5 mining sidecar 验证成功，后续 Python 原生面（VT/DSA 相关能力）优先评估 sidecar 而非移植。

## 传输形态演进判据（2026-09-09 增补）

「每任务 spawn」是低频长任务（分钟级，如 mining）的正确形态；高频短调用按以下判据演进，均不改变 JSONL 协议与安全边界：

- **高频短调用的 Python 需求**（同一函数单日调用 >1k 次，或响应要求 <100ms）→ 升级**常驻 warm worker 池**变体（常驻进程 import 一次 + JIT 预热，单次调用 ≈ IPC 往返 0.1–5ms，vs spawn 的 ~3s import 税 + 300–600MB 冷内存）；Launcher 协议层（JSONL 编解码/取消/超时）与进程层解耦，池化只换进程层。
- **进入盘中热路径的数值算子**（tick/轮询级求值）→ 不走 Python，**下沉 Java 主干轨**移植（golden 对拍纪律照旧）。
- 大数据量交换 → Arrow IPC/Flight（polars 原生 Arrow）配合池化。

## 附录：传输库调研——JPyxie 不采用（2026-09-09）

评估 [maksymuimanov/jpyxie](https://github.com/maksymuimanov/jpyxie)（= w4t3rcs/spring-boot-python-executor fork；8 stars / v1.0.0 / MIT / 要求 Spring Boot 3.5.3+）：Java 执行 Python **代码字符串片段**的门面（SpEL 变量注入 → local 子进程 / REST 容器 / gRPC 容器三通道 → `o4java{result}` 标量提取），附 AOP 注解、四级 SHA-256 结果缓存、RestrictedPython 沙箱包装。

**不采用的裁决**（非显而易见，记录防重提）：① 执行模型是「源码字符串→标量」，无流式进度/取消/RSS 遥测/大产物通道——mining 长任务与本仓 ADR-0007 的原码直跑（DATA_DIR 文件面 + 模块级函数）均不适配；② 高频场景下每次传源码重编译，无已预热模块的函数调用优势；③ 锁定 Spring Boot 3.5.x，本项目 SB 4.1 兼容风险由 8-star 社区项目承担不合理。**可借鉴两项**（记入未来「用户自定义 Python 执行面」ADR 候选清单）：RestrictedPython 受限执行包装（沙箱双保险候选）、结果缓存四级 SHA-256 键设计。

## 落地校验（2026-09-09，M4.5 票07）

M4.5 mining sidecar 全链验证成功，「后续 Python 原生面优先评估 sidecar」的
触发条件达成。证据：真实数据面 run succeeded（50 标的/241 bar，1.5s，
peak_rss 296MB 遥测回传）；SSE 全事件链 + Last-Event-ID 续传；同指纹双跑
对拍一致（Java 门房编排 vs 直接 python：终态/候选数/artifact 键三面一致，
CI run#65）；协作取消（cancelled，exit 0）；门房超时 destroy→failed；
配额 429/提额即生效；隔离 404。deviations 详见
`docs/m4p5-mining-sidecar-deviations.md`（B 节传输协议/D 节状态机并发教训
/E 节 JLS 15.25 拆箱陷阱/F 节自定义因子导出 slug 裁决）。
