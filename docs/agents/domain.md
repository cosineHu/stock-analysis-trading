# Domain Docs

How the engineering skills should consume this repo's domain documentation when exploring the codebase.

## Before exploring, read these

- **`CONTEXT.md`** at the repo root, or
- **`CONTEXT-MAP.md`** at the root if it exists: it points at one `CONTEXT.md` per context. Read each one relevant to the topic.
- **`docs/adr/`**: read ADRs that touch the area you're about to work in.

If any of these files don't exist, **proceed silently**. Don't flag their absence; don't suggest creating them upfront. The `/domain-modeling` skill (reached via `/grill-with-docs` and `/improve-codebase-architecture`) creates them lazily when terms or decisions actually get resolved.

## File structure

Single-context repo:

```
/
├── CONTEXT.md
├── docs/adr/
│   └── 0001-*.md
├── backend/        # Java COLA 六模块
└── frontend/       # 双前端（desktop vendor / mobile 自研）
```

## Use the glossary's vocabulary

When your output names a domain concept (in an issue title, a refactor proposal, a hypothesis, a test name), use the term as defined in `CONTEXT.md`. Don't drift to synonyms the glossary explicitly avoids.

If the concept you need isn't in the glossary yet, that's a signal: either you're inventing language the project doesn't use (reconsider) or there's a real gap (note it for `/domain-modeling`).

## Flag ADR conflicts

If your output contradicts an existing ADR, surface it explicitly rather than silently overriding:

> _Contradicts ADR-0007 (…), but worth reopening because…_

## 本仓库的领域文档起点

- **`CONTEXT.md` 已建立**（项目特有概念词汇表：注册跟踪/监控规则/T+1 成交口径/降级点亮/受管 Sidecar 等）——词汇以此为准。
- **`docs/adr/` 0001–0009**：COLA 六模块 / checkpoint 分层 / 双主源 thscode / 三层数据归属 / agentscope 运行时 / 双前端双契约 / Java 主干-Python sidecar / DSA 资产移植替代 / 工作台风格与 adapter-infra 边界。
- 设计基线：`docs/INTEGRATION-PLAN.md`（路线图 M0–M10 与 §十二 工程保障；路线图表行带完成注记）。
- 上游 checkpoint：`docs/upstream/upstream-lock.yaml`（五仓钉子与巡检注记）、`docs/upstream/port-trace.yaml`。
