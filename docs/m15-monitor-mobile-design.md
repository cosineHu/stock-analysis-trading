# M15 设计纪要：告警可管（Monitor on Mobile）——监控闭环的移动最后一环

> 状态：设计稿（2026-11-19 起草）。前置事实：M14 四票闭环（回测留痕/
> 历史端点/移动回测页/午夜 flaky 修复，446/446 绿，`d2948dfa8c`）；上游
> 三仓例行巡检无必须吸收面（补记八十五）。本文回答：**移动端第 3 个 tab
> （提醒）为什么还只是「只读 MVP」——告警的移动最后一环缺在哪**。

## 一、断点诊断（数据面实证）

| # | 断点 | 证据（2026-11-19 实测） | 对应理念 |
|---|---|---|---|
| 1 | **规则建不了**：移动端能看规则/启停/删除，但新建与条件编辑「归桌面」——盘中想加一条「跌破均线提醒」必须开电脑 | `AlertsPage.tsx:7` 注释自述「只读 MVP，CRUD 完整面在桌面端」；`monitor.ts:179-181` 明示「新建/条件编辑仍归桌面」 | 告警即配即用断在移动：发现异动（异动雷达/信号库都在移动）→ 配规则却要回桌面 |
| 2 | **规则测不了**：`POST /test-ladder`（命中预览）/`POST /trigger-ladder`（强制触发一次验证全链）两端点在册，移动端零调用——新配的规则只能等真实行情验证 | `MonitorTspController.java:98,104`；monitor.ts 无此二调用 | 配了不测 = 上线靠赌；桌面有测试面，移动没有 |
| 3 | **触达不可调**：MONITOR_HIT 告警的外推（渠道集合/节流/免打扰时段）在 `notification_routes` 表，移动端零配置 UI——手机收不到告警时无法自查「路由停了还是免打扰了」 | `NotifyRouteController`（GET /list + PUT）移动端未调用；`SettingsPage` 仅 WebPush/jpush 设备注册；`NotifyDispatchExe.java:106-120`（无路由→不投递/quiet→deferred） | 触达是告警的最后一厘米：SSE 站内有了，外推链路移动不可见 |
| 4 | **助手不知回测史**（M14 延伸）：`backtest_runs` 留痕表已入仓，助手工具面无回测历史工具——「上周跑的均线多头结果如何」助手只能编或拒 | `AssistantToolCatalog` 无 backtest runs 面；留痕表读面 BacktestRunsExe 已就位（M14-P2） | 验证可存续（M14）之后是验证可对答 |

**公理线**：M13「判断可复盘」→ M14「验证可存续」→ M15「**监控可闭环**」
——发现异动 → 配规则 → 测规则 → 收告警（站内 + 外推）→ 调触达，全程
移动端可完成。桌面不再告警域的必经之路。

## 二、M15 设计：四票

### P1 规则新建/编辑（AlertsPage 表单化；纯前端——端点全在）

1. **条件编辑器**（最重的一票）：type/scope/direction/severity/cooldown
   + conditions 多条件行（field + op + value，`/api/monitor-rules/options`
   端点提供合法枚举——移动端尚未消费，本票接线）+ logic（AND/OR）+
   message + webhook 开关。表单控件全用原生 input/select（LotsPage
   惯例，轻依赖）
2. **新建 + 编辑共用一卡**（POST 即 upsert，`monitor.ts.saveRule` 已接
   ——api 层零改动，页面层补表单与提交）
3. 编辑入口 = 详情 Popup 加「编辑」按钮（现只读详情数据已够回填表单）

### P2 规则测试面（两端点接线；小票）

1. 详情 Popup「模拟命中」按钮 → `POST /test-ladder` → 命中预览卡
   （哪些标的在当前数据下会触发——不落库不广播，纯预览）
2. 「强制触发一次」按钮 → `POST /trigger-ladder` → 走真实发布链
   （落 alerts + SSE + MONITOR_HIT 外推）→ 告警历史立即可见
   ——全链路自证「配了就能收到」
3. 二次确认弹层（trigger 是真实副作用，防误触）

### P3 通知路由移动面（SettingsPage 告警触达区）

1. **路由卡（可编辑）**：MONITOR_HIT 行——渠道多选（channel_ids）+
   节流秒 + 免打扰时段（quiet_start/quiet_end）+ 启停；PUT
   `/api/settings/notify/routes` 已在（api 层薄封装即可）
2. **渠道卡（只读 + 测试）**：渠道列表（类型/enabled）+「发送测试」
   按钮（`POST /{id}/test`）——渠道 CRUD 含密钥 config **不做**（密钥
   管理归桌面，移动端不碰 secret）
3. 无路由行时如实提示「未配置外推路由——告警仅站内可见」（与
   NotifyDispatchExe 无路由不投递语义对齐）

### P4 助手回测历史工具（`get_backtest_runs`；小票，M14 延伸）

- 工具 schema：`limit`（1-20 缺省 5）+ `status` 可选过滤——薄封装
  `BacktestRunsExe.list`（留痕表读面复用，gateway 32KB 护栏照抄）
- systemPrompt 加一行「回测历史可查」——助手即可答「上次均线多头
  回测结果」「最近几次失败的回测」——真数据零编造
- 列表行投影直接复用 P2 契约键（total_return/max_drawdown/sharpe）

## 三、验收表

| 票 | 验收（全部 GUI 活体 + API 终态双证） |
|---|---|
| P1 | 移动端新建规则（双条件 AND）→ 列表出现 → 桌面/DB 可见同一条；编辑改阈值 → 保存 → 详情回显；options 枚举非法值 400 如实 |
| P2 | test-ladder 预览卡出现命中标的（不落库——alerts 表行数不变）；trigger-ladder 二次确认后 alerts 表 +1 行 + 告警历史立现 + SSE 事件到达 |
| P3 | 路由卡改节流/免打扰 → PUT 200 → 回读一致；渠道「发送测试」返回投递结果；无路由行如实提示 |
| P4 | 助手答「最近的回测」调 get_backtest_runs 真数据；工具足迹可见；limit 过滤生效 |
| 回归 | 全 reactor 绿；双真实编译门；不触发 CI（额度恢复后统一补跑，既定决定） |

## 四、明确不做（红线与边界）

- **渠道 CRUD 移动端不做**：config 含 webhook 密钥/邮箱凭据——密钥管理
  归桌面（移动端只读 + 测试）
- **不做新规则类型/指标**：type 枚举以 options 端点为准（移动端是管理
  面不是新能力面）
- **不做告警聚合摘要/统计**：告警历史保持事件流语义（M3 决定延续）
- **不做推送通道扩容**（短信/电话）：外推通道四类（feishu/wecom/email/
  generic_webhook）已够，扩容是桌面域议题
- **助手不做规则写操作**：规则创建保持人唯一入口（AI 写监控规则贴近
  自动化荐股边缘，红线推论）

## 五、落位与依赖

- P1 → P2 依赖链（先能建再能测）；P3、P4 完全独立可并行
- P1/P2 触点：AlertsPage 表单化 + monitor.ts 补 options/test/trigger 三
  调用（api 层 saveRule/deleteRule 已在）；P3 触点：SettingsPage 告警
  触达区 + api/notify.ts 新建（薄封装）；P4 触点：AssistantToolCatalog
  schema + AssistantToolGateway case（M13-P3 同款两文件）
- 零新表、零新迁移、零新外部依赖——纯消费面，风险最低档
