# AGENTS.md

量化交易智能工作台——基于 COLA 分层架构（JDK 25 + Spring Boot 4.1）的量化交易工作台，集成 tick-stock-panel / Vibe-Trading / daily_stock_analysis 三个上游。

## 项目导览

- **设计方案（必读）**：[docs/INTEGRATION-PLAN.md](docs/INTEGRATION-PLAN.md)——架构、路线图 M0–M10、checkpoint 机制、工程保障
- **目录**：`backend/`（Java COLA 六模块，Maven root 在此）· `frontend/`（desktop vendor / mobile 自研）· `docs/` · `external/`（上游 subtree）
- **构建**：`cd backend && ./mvnw test`（要求 JDK 25）
- **分层规则**：`start → adapter → app ─┬→ infrastructure → domain → client`；Gateway 接口在 domain，实现在 infrastructure；app 按业务域分包

## Agent skills

### Issue tracker

Issues 以本地 markdown 文件形式存放在 `.scratch/<feature>/`（spec 为 `spec.md`，一票一文件于 `issues/`）。See `docs/agents/issue-tracker.md`.

### Triage labels

五个规范角色标签按默认字符串使用（`needs-triage` / `needs-info` / `ready-for-agent` / `ready-for-human` / `wontfix`），记录于 issue 文件的 `Status:` 行。See `docs/agents/triage-labels.md`.

### Domain docs

Single-context：根 `CONTEXT.md` + `docs/adr/`（懒创建）；`CONTEXT.md` 尚未建立时以 `docs/INTEGRATION-PLAN.md` 为设计基线。See `docs/agents/domain.md`.
