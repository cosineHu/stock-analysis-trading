# 用户体系 v2：公共只读面 × 用户级隔离（2026-09-13）

> 落地：WebSecurityConfig 公共 GET 集 + `GuestPublicAccessFlowTest` + 桌面注册 UI
> （vendored Auth.tsx）。设计基线上承 INTEGRATION-PLAN §9（M1 用户域）与 ADR-0006。

## 1. 可见性矩阵（visibility matrix）

| 层 | 端点（GET） | 匿名游客 | 登录用户 | 依据 |
|---|---|---|---|---|
| **公共市场面** | /api/overview/market | ✅ | ✅ | 全局行情聚合，非用户数据 |
| | /api/intraday/indices | ✅ | ✅ | 核心指数快照 |
| | /api/screener/limit-ladder | ✅ | ✅ | 连板梯队（enriched 派生） |
| | /api/heatmap/sectors | ✅ | ✅ | 板块热力图；密钥链走系统降级 |
| | /api/ext-data/** | ✅ | ✅ | 概念/行业分类数据 |
| | /api/knowledge/entries[/{id}] | ✅ | ✅ | 研究知识库（只读） |
| | /api/fund/profile\|nav\|snapshot\|holdings | ✅ | ✅ | 基金公开资料（fuyao；M33 补 holdings 白名单漏配） |
| | /api/events/calendar\|earnings\|{id} | ✅ | ✅ | 事件日历/财报预约 |
| | /api/ai/reports[/{id}] | ✅ | ✅ | AI 日报（系统级产物，V24） |
| | /api/market-recap\|stock-analysis\|financials/reports、/api/regime/coverage | ✅ | ✅ | 报告/状态面；**M78 起报告列表按 owner 过滤**——匿名/他人只见空数组，写面（POST/DELETE）仍须登录 |
| | /api/futures/if-brief | ✅ | ✅ | 股指期货基差/活跃度（M82，非用户数据） |
| | /api/data/status | ✅ | ✅ | 存储状态面 |
| **认证面（写/计算/管理）** | POST/PUT/DELETE 全部 · analyze · fetch · rerun | ❌ 401 | ✅（部分 ADMIN） | 变更与 LLM 成本必须落账到人 |
| **用户级独立面** | /api/watchlist /api/monitor-rules /api/alerts /api/track/** /api/ai/research/** /api/settings/** /api/custom-signals /api/pipeline/** /api/data/dump/**(ADMIN) /api/admin/**(ADMIN) | ❌ 401 | ✅（按 userId 隔离） | 自选/规则/会话/凭证/偏好归用户 |
| **全局单份池写面** | POST/PATCH /api/backtest/guardian/**（adopt·drop·rerun·run·combinations·config）· PUT /api/events · PUT /api/knowledge/entries/{id}/conclusion | ❌ 401 | ✅（**ADMIN**：GUARDIAN-403 / EVT-403 / KNOW-403） | M107：档案池键=策略 id、配置是 SYSTEM 层单份——写权归 ADMIN，读面（guardian overview/runs/SSE/lab report）登录即可 |

规则口径：
1. **只放 GET**——公共集全部显式 `HttpMethod.GET`，任何 POST/PUT/DELETE 落
   `anyRequest().authenticated()`（公共路径上的写面实测 401，见 FlowTest）。
2. **ADMIN 规则先于公共规则**——/api/data/dump、/api/admin 等管理面前缀优先匹配。
3. **guest 安全审计**——公共 GET 链不得触碰 `UserContextResolver.currentUserId()`
   （匿名即抛）。审计记录：
   - `OverviewTspController/ScreenerTspController/ExtDataTspController/IntradayTspController/
     ReportsRegimeTspController`：无用户依赖，天然干净；
   - `ReportTspController`、`KnowledgeController`、`EventController` 的 GET「登录门面」
     显式移除（写面 userId 语义保留）；
   - **fuyao 密钥链匿名降级**：`FuyaoKeyResolver.resolveForCurrentUser()` 匿名感知
     （`UserContextResolver.currentUserIdOrNull()` 判定）→ 游客走
     `resolveForPublic()`（env → SYSTEM 池，跳过 user_secrets——游客本就无用户凭证层）。
     消费方：事件日历风向标/热力图/基金三端点。

## 2. 注册与登录

- 后端既有完备：`POST /api/auth/register`（策略门 OPEN/INVITE/CLOSED + 用户名
  3-32 字母数字下划线 + 密码 ≥8 + 唯一性 + 首用户自动 ADMIN + 审计）。注册策略
  配置 `app.auth.registration-strategy`（缺省 OPEN）。
- **新增**：`GET /api/auth/status` 增 `registration` 字段——前端据此渲染/隐藏注册入口。
- **桌面 web**（vendored Auth.tsx，上游文件直改——**subtree 冲突清单**在册，
  下次 subtree pull 需手工保留）：
  - 登录态加用户名字段：留空 = 主账号（tsp-bridge 单密码语义，兼容上游），填了
    按多用户登录；
  - 注册模式（registration=OPEN/INVITE 可见，CLOSED 隐藏）：用户名/昵称/邀请码
    （INVITE）/密码+确认，注册成功自动登录。
- **移动端 /m/**：LoginPage 本有注册双模式（M9），无需改动；游客打开 /m/ 市场页
  即可浏览（公共面 200），用户级页面的 401 由 client.ts 统一跳登录——天然成立。
- 测试：`AuthFlowTest`（注册登录全链）、`UserRegisterCmdExeTest`（策略/校验分支
  纯单测，4/4）、`GuestPublicAccessFlowTest`（游客层契约 3/3）。

## 3. 密钥与配额的归属边界（不变量）

- **用户触发**（研究 Agent/回测/analyze）→ 用户凭证优先链（user_secrets → env →
  SYSTEM 池），配额记 userId。
- **公共只读面**（游客/登录均可能触发）→ 仅系统通道（env → SYSTEM 池），绝不去
  读用户密钥——公共页面的 LLM/fuyao 成本归属系统，不窥探用户配置。
- **全局管道**（盘后/轮询）→ SYSTEM 池直取（既有边界，不变）。

## 4. 遗留与后续（有意不做，票在 .scratch/upstream-absorb-20260913/）

- 桌面全站游客浏览（router 级 guest mode）：涉及 vendor 路由 surgery，暂以 API 层
  公共化 + 桌面登录页注册为先；公共数据可通过 /m/ 或 API 直接消费。
- 注册风控加固（IP 频控/邮箱验证）：单实例自托管形态暂无必要，INVITE/CLOSED 已
  提供运营闸门。
- 报告页横幅渲染 methodology_hash（API 已透出，模板展示待 UI 票）。
