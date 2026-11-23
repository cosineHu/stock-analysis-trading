# AGENTS.md

量化交易智能工作台——基于 COLA 分层架构（JDK 25 + Spring Boot 4.1）的量化交易工作台，集成 tick-stock-panel / Vibe-Trading / daily_stock_analysis 三个上游。

## 项目导览

- **设计方案（必读）**：[docs/INTEGRATION-PLAN.md](docs/INTEGRATION-PLAN.md)——架构、路线图 M0–M10、checkpoint 机制、工程保障
- **目录**：`backend/`（Java COLA 六模块，Maven root 在此）· `frontend/`（desktop vendor / mobile 自研）· `docs/` · `external/`（上游 subtree）
- **构建**：`cd backend && ./mvnw test`（要求 JDK 25）
- **分层规则**：`start → adapter → app ─┬→ infrastructure → domain → client`；Gateway 接口在 domain，实现在 infrastructure；app 按业务域分包

## 工程约定（实测踩坑固化）

- **HTTP 契约键 snake_case**：对外 REST 响应中的 record/公共字段类，凡 camelCase 组件对应 snake 契约键（`upstream_head`/`behind_count`/`logic_chain`…）必须 `@JsonProperty` 显式映射——Jackson3 按 accessor 名序列化，不加注解输出 camelCase 偏离契约（M7/M8 三次实测）。验证法：FlowTest 断言逐键。**反序列化同规则**：请求体 record 的组件名就是它接受的键名，snake 请求体落到 camel 组件上全是 null（M110 实证：移动端保存告警路由恒失败 NOTIFY-005「事件类型: null」，真因是 `event_type` 对不上组件名 `eventType`——错误文案把人引向语义而不是键名，排查成本极高；同批 `channel_type` 也让渠道行读成 undefined）。**静态守卫**：`scripts/dev/check-contract-camel.py --check`（CI endpoint-guard）**双面扫描（M122）**：控制器返回面可达 record + `@RequestBody` 请求体可达 record，未映射的大写字母组件即失败（注解属性如 `@RequestBody(required=false)` 不挡类型抽取）；存量登记 `docs/api-contract-camel-baseline.json`（返回面）与 `docs/api-contract-camel-request-baseline.json`（请求面），只减不增按档生效。请求面存量 3 record/7 键均为**两端自洽 camel**（RegisterCmd.inviteCode——移动端 register 发的就是 `inviteCode`；LlmConfigCmd/DataSourceCmd——票16/18 API 面全 camel 无前端消费者），改名反而破坏在用链路。守卫**不覆盖** Map 投影型响应/请求（键是运行期字面量），那类只能靠 FlowTest 逐键——别因为守卫绿就认为 Map 面也验过了。
- **AI 域 fail-closed 前置**：AI_* env 缺失时 agentscope starter 仍装配空 key Model bean——仅判 `model == null` 不够，调 LLM 前必须 `ModelFactory.isConfigured(...)` 显式检查（否则真发 HTTP 重试 60s 才失败）。**Spring 构造器注入 `ObjectProvider<Model>` 同样要在构造期按 isConfigured 短路成 null**，否则 `agent != null` 使既有 AI-101 闸门失效：盘后管道完成回调在 rerun 请求线程里同步调 AI 编排，一次 rerun 被拖 270s（M31 实证：三个 FlowTest 因此各 275–549s，全 reactor 32:42 → 11:50）。
- **Maven 并发互斥**：多个会话/子代理并发 `mvnw install` 会互相覆盖 `~/.m2` jar（验证法：unzip jar grep 新类字符串）。并行作业约定：子代理只跑自己模块的 `test -Dtest=...`，`install`/全 reactor 归主线单点执行；重装后重启 8080 后端（devtools 热重启撞 jar 中间态会 ZipException）。
- **虚拟线程无 SecurityContext**：异步/Reactor 线程调 `UserContextResolver` 消费方（配额闸/回测作业）前，须桥接 SecurityContext 或固化 userId（M8 EventAnalysisExe.TurnSession 先例）。
- **Redis 必须配命令超时**：会话由 `spring-session-data-redis` 承载，每个已登录请求都要 `hGetAll` 校验会话。Lettuce **默认无命令超时**——Redis 容器抖动/重启后旧连接僵死，请求线程被无限期 park 在 `LettuceConnection.await()`，整个 Web 层连带挂死（M104 实证：`/api/data/status` 挂 120s+ 不返回，jstack 全是 `CompletableFuture.get` on `hGetAll`）。`application.yaml` 已设 `spring.data.redis.timeout: 2s` + `connect-timeout: 2s`；验证法：`docker stop redis` 后请求应在数秒内返回 500 而非挂死。诊断口诀：**请求无响应先 jstack，看是不是全 park 在 Redis**。
- **公共读端点接入三处同步**：新增「公共市场面」GET 端点（匿名可读）时，`WebSecurityConfig` 的 `requestMatchers(HttpMethod.GET, ...)` 白名单、`docs/user-system.md` 访问矩阵、`GuestPublicAccessFlowTest` 公共循环三处都要跟上——M33 实证 `/api/fund/holdings` 与同族三端点同为 fuyao 公开披露资料，接入时白名单漏配成匿名 401；登录用户无感（天然掩护），只有匿名游客桌面页少一块数据。验证法：FlowTest 里加匿名 HttpClient 直 GET 断言 200。
- **javadoc 写「待补」≠ 没人做过**：动「已知限制/待办」前先全局 grep 现有实现——票据清偿后 javadoc 常没回写（M35 实证：MobileHostingConfig 写「SPA fallback 待补」，票 08 的 MobileSpaFallbackFilter 早已清偿，我照注释新写 resolver 成了重复建设且永远不被调用——「测试绿」是既有机制在扛）。同理：同路径入口类端点改动前先 grep controller/filter 映射（M34 的 Ambiguous handler 同族教训）。验证法：新机制加打点（日志/断点）证明是**自己**在起作用，再收绿灯。
- **全局单份资源的写面必须收敛 ADMIN**：守护档案池 `user_data/strategy_guardian/` 的键是**策略 id**（策略目录全局共享 → 同一策略只能一份档案），`guardian.*` 五键配置也在 SYSTEM 层单份。多用户下写面不设门时，任一普通用户 `drop` 即删他人档案、`PATCH config` 即改全局闸。故 `GuardianTspController` 七条写映射（adopt/drop/rerun/run/combinations·scan/combinations·create/config PATCH）在正文首部过 `GuardianAdminGate.requireAdmin()`（非 ADMIN → 403 `GUARDIAN-403`），读面保持登录即可（共享分析态）。**新增写端点必须同步加门**——静态守卫 `scripts/dev/check-guardian-admin-gate.py --check`（CI endpoint-guard）会红。判定单点 `UserRepository.isAdminMember(long)`，**与 `firstRealActiveAdmin()` 不可混用**（后者是「借用身份」刻意排除 V39 SYSTEM 哨兵 id=0，前者判成员资格而哨兵属 ADMIN 是设计语义）。同族先例：EVT-403 / KNOW-403。
- **脱敏占位符不得落盘；文本扫描绿 ≠ 文件可执行**：编辑含 `JSON`/`SSE` 等词的脚本时，占位符被当字面量写进源码的事故已发生一次（M109：`e2e-report.mjs` 里出现 `JSON.stringify`，`SyntaxError: Missing } in template expression`），而 `e2e-assert-audit.py` 是**文本扫描**——只要端点字面量与断言正则还在，源码语法坏成什么样它都报 0 发现，与 M106（附录生成器报 in sync 而控制器名全是「？」）同族：**校验器自洽不构成文件正确的证据**。防腐两道且必须互不重叠：①写后 `node --check` 全部 `scripts/dev/e2e-*.mjs`（CI endpoint-guard 的 `e2e scripts parse` 步已固化）；②改动含占位符时按**字节**复核（`python -c "print(open(f,'rb').read().count(b'\xe5\xb7\xb2\xe8\x84\xb1\xe6\x95\x8f'))"`），不靠肉眼。推广：新增任何静态守卫都要问一句——**它扫的是文本，还是它声称保真的那个事实**。
- **e2e 登录链不得假设 admin/默认密码**：真实部署是**多用户库**，脚本写死 `admin` + 默认密码必然 401，且 401 雪崩会把真缺陷整片埋掉（M104 修了 5 个脚本、M109 才发现 `e2e-report` 被漏掉——「整批修」不等于「修全」，**全量复跑才是唯一可靠验证**）。统一口径：专属固定账号（`E2E_<DOMAIN>_USER`，默认 `e2e_xxx`）`register`（已存在忽略 400）+ `login` + `/api/auth/me` 回用户名断言；仅确需 ADMIN 的步骤用 `E2E_ADMIN_PASSWORD`，缺失时**明确 SKIP**（不是 FAIL）。顺手好处：普通账号跑成的脚本本身就是「USER 可用」的线上证据（M107 读面开放即靠这条锚住）。
- **tsp 上游 diff 默认要全吸收，不得凭基线陈旧判「假阳性」**：本仓 Java 代码是 tsp（tick-stock-panel）Python 源码的重写移植，`port-trace.yaml` 里 traced 文件的上游 commit（哪怕基线 commit 落后上千）语义上直接权威——2026-11-21 用户明确纠正：「上游的 tsp 是可以全吸收的因为本就是基于它使用 Java 重构的」。曾把 `upstream-sync` 的 Tier C P0 一律归为「路径关键词假阳性/陈旧基线」而整批跳过（M50 初稿），这是错误口径。正确做法：逐条 `git show <commit> -- <traced path>` 读真实语义改动（涨跌停规则/交易日探针/量比公式/T+1/因子 DSL/策略阈值…），与 Java port 逐类对照，确认已 port 的标明 file:line、未 port 的按数据口径优先级补进里程碑；只有**确认是纯 refactor/docs/perf/二进制资产 churn**才可跳过并给证据。README/sponsor 横幅类（3 commits）不跟是独立决策，不代表 traced 源码 diff 也不跟。

## Agent skills

### Issue tracker

Issues 以本地 markdown 文件形式存放在 `.scratch/<feature>/`（spec 为 `spec.md`，一票一文件于 `issues/`）。See `docs/agents/issue-tracker.md`.

### Triage labels

五个规范角色标签按默认字符串使用（`needs-triage` / `needs-info` / `ready-for-agent` / `ready-for-human` / `wontfix`），记录于 issue 文件的 `Status:` 行。See `docs/agents/triage-labels.md`.

### Domain docs

Single-context：根 `CONTEXT.md` + `docs/adr/`（懒创建）；`CONTEXT.md` 尚未建立时以 `docs/INTEGRATION-PLAN.md` 为设计基线。See `docs/agents/domain.md`.
