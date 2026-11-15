# 设置项写开关与 ext-data 回移 — 判定记录

> 2026-11-12 · 回应 2026-11-12 端点复核对齐后暴露的两大族缺口。
> 端点口径修正的成因见 `docs/upstream/checkpoint-2026-11-11.md`「端点脚本自身的判定缺陷」。

## 本轮总账

| 阶段 | LIVE 缺口 | 说明 |
|---|---|---|
| 复核前（旧口径） | 52 | 抽取器三处漏报，真实面被算少 |
| 修正口径后 | 150 | 三处漏报暴露（含 44 个偏好写开关、ext-data 16） |
| 本轮补完后 | 48 | 见下「本轮消除的族」 |

**剩余 48 条集中在两族**：模拟盘 15（未规划子系统，上游 1212 行资金记账域）与
策略守护 8（批量回测编排 + 观察/退役周期状态机，同样是未规划子系统）。
其余为零散单点（regime 5、数据完整性 3、RPS 2、复盘 2 等）。

### 本轮消除的族

| 族 | 消除 | 做法 |
|---|---|---|
| 设置项写开关 | 41 | 落库 8 组 / 拒绝 33（见下 §一） |
| 扩展数据表 | 16 | 实现 8 / 拒绝 8（见下 §二） |
| 设置中心零散 | 13 | 语义处理器 |
| 财务表 + AI 报告 | 9 | 真读 parquet + 报告 CRUD；分析流拒绝 |
| 策略执行 | 7 | run/run-all 别名；build/ai 拒绝 |
| 自选导入 | 4 | import-codes 真做；csv/image 拒绝 |
| 任务注册表 | 2 | 内存态 + TTL |
| K 线体检 | 2 | 分钟缺口真算；回补拒绝 |
| 升级守卫 | 4 | status 如实 enabled:false；动作拒绝 |
| 其余单点 | 6 | 数据版本 / 表 schema / workload 真做 |

---

## 为什么这两族值得做

复核对齐后 LIVE 缺口从 52 涨到 150，不是两天坏了 98 个端点，而是抽取器三处漏报
被修掉后**长期不可见的缺口露出来了**。其中两族占了一半以上，且都是「用户点得到」的面：

| 族 | 数量 | 症状 |
|---|---|---|
| 设置项写开关 | 41 | 设置页几乎每个开关点下去都是 405/404；「菜单设置」页保存后毫无效果 |
| 扩展数据表 | 16 | 新建扩展表、编辑表定义、JSON 写入、配置导出/导入全部 404 |


---

## 一、设置项写开关：落库 41 / 拒绝 33，判据是「谁读这个值」

### 判据

上游 46 个 `PUT /api/settings/preferences/*`。逐个找消费方后分成两类：

**能落库的前提是「前端会把它读回去并据此改变行为」**。vendor 前端的读法很统一：
`usePreferences()` → `prefs?.<key>`。落库后 `GET /api/settings/preferences` 把用户值
叠在默认值之上，开关当场生效。

**必须拒绝的情形是「要生效需要一个本仓不存在的后端子系统」**。落库会让用户看到
「已开启」而实际什么都不发生——那是**说了做不到**，比 404 更糟：
404 至少诚实地表示「这里没有」。

### 落库的 8 组

| 键 | 前端消费方 | 落库后真的会变 |
|---|---|---|
| `nav-order` | `Layout.tsx` navItems 按它重排 | ✅ 侧栏顺序 |
| `nav-hidden` | `Layout.tsx` | ✅ 隐藏项 |
| `dashboard-layout` | `useDashboardLayout.ts` | ✅ 看板布局（null=恢复默认） |
| `watchlist-columns` | `lib/watchlist-columns.ts` | ✅ 自选列（后端优先，localStorage 兜底） |
| `screener-result-columns` | `lib/screener-columns.ts` | ✅ 策略结果列 |
| `assistant-mask` | `AssistantDrawer.tsx` | ✅ 毛玻璃遮罩 |
| `watchlist-groups-in-nav` | `Layout.tsx` / `WatchlistGroups.tsx` | ✅ 自选分组入导航 |
| `realtime-quotes` | `Layout.tsx` / `MiningWorkbench.tsx` / `Data.tsx` | ✅ 实时行情 SSE 刷新 |

另加 `realtime-monitor`（一个 save 覆盖整屏 7 个子键：`sse_refresh_pages` /
`screener_auto_run` / `minute_intraday_refresh` 等），按 IOC 只写提交过的键——
未提交的键不写成 null。

### 拒绝的 33 条，按缺失的子系统分组

| 缺什么 | 端点 |
|---|---|
| 分钟同步调度 | `minute-sync`、`minute-batch-compress`、`daily-batch-compress`、`minute-batch-symbols`、`daily-batch-symbols` |
| 通知投递（走渠道面） | `feishu-webhook`、`wecom-webhook`、`custom-webhook`、`email-smtp`、`wecom-bot`、`wecom-bot-toggle`、`webhook-enabled-default`、`webhook-default-channels`、`webhook-test`、`system-notify` |
| 复盘子系统 | `review-schedule`、`review-push`、`market-recap-prompt` |
| 深度盘口 | `depth-polling-interval`、`depth-finalize-time` |
| 管道调度 | `pipeline-schedule`、`pipeline-pull-types`、`pipeline-index-symbols`、`instruments-schedule` |
| 批量参数 | `enriched-batch-size`、`index-daily-batch-size`、`data-source-job-timeouts`、`backtest-worker-rss-limit` |
| regime 计算面 | `pipeline-regime-enabled`、`regime-batch-params`、`mainline-filter` |
| 限价阶梯巡检 | `limit-ladder-monitor`、`limit-ladder-monitor/run` |
| 端点/范围由 env 固定 | `quote-interval`、`realtime-quote-scope`、`data-providers` |
| **确认闸门恒开** | `assistant-auto-approve` |

### 两处特别说明

**`assistant-auto-approve` 必须拒绝。** 上游语义是「打开后动作工具不经确认直接执行」，
前端把它渲染成「已开启: 助手会不经确认直接写入」。本仓助手的确认闸门
（`PendingActions`）对所有写工具**恒开**且没有免确认分支。落库这个偏好会让那句
警告文案变成假话——用户以为关了闸门，实际每次仍会弹确认卡；反过来若真按它关闸门，
就给写工具开了一条绕过用户确认的通道。当前位置（拒绝 + 说明原因）是唯一诚实的选项。

**`nav-order` / `nav-hidden` 的原实现理由是错的。** 它们原本在
`SettingsTabsTspController` 里如实拒绝，注释写「本部署导航为固定投影，不支持界面覆写」。
复核 `Layout.tsx` 发现 navItems 就是按 `prefs?.nav_order` 重排、按 `nav_hidden` 隐藏的——
理由不成立，功能被一句错误的注释挡掉了。现改为一并落库。

### 存储

复用配置中心 `user_config_values`（复合主键 `(user_id, config_key)`，天然用户隔离），
键加 `pref.` 前缀避免与注册表键撞名。值以 JSON 文本存（`to_jsonb(?::text)`），
读回反序列化——布尔/数字/数组/对象的类型信息无损，不必为每个键登记
`config_definitions` 行。坏值（读不出来的 JSON）降级为「未设置」而不是让整个设置页打不开。

---

## 二、ext-data：实现 15 条真数据面，拒绝 8 条

### 实现

| 端点 | 说明 |
|---|---|
| `POST /api/ext-data` | 新建（重名 400，非法 id 400，重复字段名 400） |
| `PUT /api/ext-data/{id}` | 编辑（只覆盖提交字段，`created_at` 不漂移） |
| `DELETE /api/ext-data/{id}` | 删配置含数据目录 |
| `GET /{id}/values` | 字段取值枚举（去重 + 计数降序，未知字段 400） |
| `POST /{id}/ingest` | JSON 批量写入（逐行校验 symbol + 配置字段，报「第 N 行」） |
| `GET /{id}/config/export` | 单表配置 ZIP（剥 URL 凭据参数 + 运行时状态字段） |
| `POST /config/inspect` | 配置包预览（不落盘，重名给 `conflict` 提示） |
| `POST /config/import` | 导入（重名 **409**，导入表 `pull.enabled` 恒 false） |

### 拒绝

| 端点 | 缺什么 |
|---|---|
| `PUT /{id}/pull`、`pull/test`、`pull/run`、`backfill` | PullScheduler（间隔/日历/交易日窗口/分页扇出）+ 密钥库 |
| `GET/PUT /{id}/api-key` | 扩展表拉取密钥库 |
| `POST /{id}/upload`、`POST /detect-fields` | CSV/Excel 解析依赖（polars 未引入） |
| `GET /{id}/series`、`dimension-intraday` | `timeseries/date=xxx/part.parquet` 分区布局 |
| `POST /{id}/fix-symbol` | 全市场代码映射表 |

**`pull` 系必须拒绝的理由**：上游 `configure_pull` 存下配置后会
`pull_scheduler.refresh()`，调度器随即开始按间隔/交易日窗口拉数据。本仓没有调度器，
静默存下配置会让用户以为定时拉取已开，而数据永远不更新。`api-key` 同理——存进去也
没有任何消费者。

**`upload` 拒绝的边界要看清**：JSON 写入（`ingest`）已实现，所以「程序化灌数」这条
路是通的；缺的只是「人手拖一个 CSV/Excel 进去」的便利入口。拒绝文案直接指向 `ingest`。

### 错误码约定

拒绝类统一 `EXTDATA-501`、形状类 `EXTDATA-002`，且**必须走 `BizException`**。
`ResponseStatusException` 被 Spring 默认处理器接管、响应体不含 message——用户只看到
「400 Bad Request」，不知道缺的是什么。这是本轮实测踩到的（FlowTest 断言 message
为空才暴露）。

---

## 验证面

- `PreferenceWriteExeTest` 17：落库读回、拒绝不落库、类型 fail-closed、
  用户隔离、坏值降级、未提交键不写 null
- `ExtDataFlowTest` 6（+3）：配置 CRUD 往返（含 created_at 不漂移）、ingest +
  values、8 条拒绝面逐条非 404 且有原因
- `ParitySweepFlowTest` 9（+1）：偏好写入后 GET 真能读回、`minute-sync` 拒绝且
  不留半截写入、`assistant-auto-approve` 拒绝、POST 触发类不裸 404
- `SettingsTabsParityFlowTest` 6：`nav-order` 期望从「400 拒绝」改为落库

## 后记（2026-11-15）

本文写作时的「剩余 48 条」是当日快照，非终态。后续演进（同见
`docs/upstream/checkpoint-2026-11-12.md`）：零散 25 条清尾（真做 10/具名
拒绝 15）→ Guardian 真做（16）→ 模拟盘真做清零（0）→ AI 助手六端点翻真。
**当前基线为空数组（LIVE 0 / DORMANT 0）**，`unported-endpoints-report.py`
复核保持 0/0。本文其余判定记录（落库/拒绝分组、契约键）不受影响。
