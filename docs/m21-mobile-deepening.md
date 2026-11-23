# M21 设计纪要：移动端功能深化族

> 2026-11-19 起草。驱动：用户「功能测试 + 补充完善移动端功能」。系统性盘点
> （36 api 模块 × 页面消费矩阵 + 对照开盘啦截图残留 + M17/M18 后端新面的前端
> 消费缺口）后收敛四票 + 一轮 GUI 功能测试扩展。

## 缺口清单（侦查实证）

| # | 缺口 | 证据 |
|---|---|---|
| 1 | `api/decision.ts` 零页面消费（死模块）——M18 四价评估建好后移动端无呈现面 | grep pages/ 无命中 |
| 2 | RecapPage 无日期切换——api 支持 `date?` 但页面无控件；开盘啦截图2 有日历步进 | grep 无 DatePicker |
| 3 | LadderPage 无晋级率段——M17 promotion 块只在首页徽章消费，天梯页（最该展示处）没有 | grep promotion 无命中 |
| 4 | 首页题材热榜标签噪声——「融资融券/深股通」等属性标签混入概念热度（ext_gn_ths「所属概念」列含属性标签） | GUI 走查截图实证 |

## 票切分

### P1 龙虎榜日期切换（RecapPage）

- 榜头加步进条：`‹ 前一交易日 · [交易日] · 后一交易日 ›` + antd-mobile
  `DatePicker`（点击日期开日历——截图2 形态简化）
- 语义：后端已兜底「无目标日 → 最近本地交易日 / 非交易日回退 fallback_prev」，
  前端只传 `date` 参数（`recapApi.dragonTiger(date)` 现成）；后一日在**无未来
  数据时**由后端回退语义自然处理（请求未来日 → fuyao 1002 → 回退最近交易日，
  state=fallback_prev 如实标注）
- 步进基准 = 当前响应 `trade_date`（不是本地钟——以数据面交易日历为准）
- 竞价对标段共享同日期（`auctionBenchmark(date)` 同步切换——两 API 同 date 参数）

### P2 LadderPage 晋级率段

- tiers 之上加「晋级率」卡：`PromotionRow[]` 表（from 层 / 昨日 N 板 / 今日
  N+1 板 / rate%），rate=null 行「样本 0」如实
- 类型已备（`ladder.ts` PromotionRow ✓ M17 加过）；口径注记（纯 enriched 本地
  口径，与 tiers 官方矩阵独立）一行小字
- 空数组 → 卡片整体不渲染（分区缺时段避免空卡占屏）

### P3 题材热榜标签质量

- `ThemeHotCard` 加属性标签排除名单（数据驱动定稿：融资融券/深股通/沪股通/
  转融券/标普道琼斯/富时罗素/MSCI概念/ST板块/同花顺细分题材转化等广义属性
  ——聚合时跳过，不冒充概念热度）
- 排除名单硬编码于前端聚合处 + 注释说明来源（ext_gn_ths 属性标签实证）

### P4 决策信号移动呈现（StockDetailPage）

- 个股详情页加「AI 决策信号」段：`decisionApi.list()` 过滤当前 symbol →
  信号卡（action/score/confidence/scale/四价，eval_status 原样）+ 全局
  stats.four_price 一行（触达率纯计数呈现）
- **空转态如实**：现部署 signals 恒空（个股 AI 报告上游稀疏）→ 段渲染
  「暂无决策信号（AI 个股分析报告产出后自动出现）」空态卡——死模块转活，
  数据流一到即现
- 红线保持：统计纯呈现不回流（M18 同纪律）

### P5 GUI 功能测试扩展

走查三页（截图+DOM 双证）：WatchlistPage（分组管理/添加/编辑）、DailyPage
（日报面）、AbnormalPage（异动雷达两段）——发现的问题现场记录，小问题当场
修，大问题登记后续票。

## 红线与验证

- 零编造：日期步进以后端交易日历回退语义为准（fallback_prev 如实标注）；
  晋级率样本 0 → 「样本 0」不造 0%；决策信号空转态如实
- 前端验收：`npm run build` + GUI 走查（新增 P5 三页 + 四票改动点复验）
- checkpoint 补记九十四 + 推送

## M103（2026-11-23）：移动端 AI 助手两处静默缺陷 + 账号安全入口补齐

### 缺陷一：会话同步从未生效（POST vs @PutMapping）

`api/assistant.ts` 的 `putAssistantSessions` 用 `apiPost` 打
`/api/custom/assistant/sessions`，后端是 `@PutMapping`。实测 405，且该函数
`catch {}` 静默——本地 localStorage 正常，用户看不出异常，只有换设备才发现
会话没同步过去。**改为 `apiPut`**。

### 缺陷二：`rounds_confirm` 无处理分支

后端 `AssistantChatExe.runLoop` 每跑满检查点（100 轮）就发 `rounds_confirm`
并阻塞等决策（120s 未决策按「停」处理）。移动端 `AssistantEvent` 类型里声明了
该事件，但事件循环里没有分支——卡片永不出现，用户干等两分钟且不知发生了什么。

**修法**：新增 `src/lib/assistantConfirm.ts`（`confirmCardOf` / `confirmButtons` /
`confirmToast` 纯函数），`AssistantPage` 改为调它。两类确认共用一张卡但
**按钮文案分开**：轮次卡「继续/停止」，写操作卡「批准执行/拒绝」。

### 缺陷三（修缺陷一时发现）：PUT 是整体覆盖，会删别的设备的会话

后端 `AssistantSessionStore.save` 用 `REPLACE_EXISTING` 整体覆盖。移动端只持有
自己那一条会话，直接 PUT 会**删掉服务端上其他设备写的全部会话**。产线实证：

```
设备B PUT 2 条 → 设备A PUT 1 条 → GET 只剩 devA-1（devB-1/devB-2 消失）
```

**修法**：新增 `src/lib/assistantSessions.ts`（`mergeForSync` / `pickActiveId`），
`api/assistant.ts` 新增 `syncAssistantSessions()`——先 GET 远端、按 id 合并
（同 id 本地优先，不同 id 全保留）、裁到 20、再 PUT。产线复证：合并后 3 条全在。

后端侧补 `AssistantApiFlowTest.sessionsPutIsFullOverwriteNotMerge`，把「整体覆盖」
这条语义锁住——若将来后端改成增量合并，测试会红，提醒重新评估客户端合并逻辑。

### 缺口四：修改密码无入口

后端 `POST /api/auth/change-password`（验旧密码 → BCrypt 换新 + 清
`failed_attempts`/`locked_until`）与桌面端入口都存在，移动端一直没有——手机
丢了想改密码自救都做不到。补 `authApi.changePassword` + MePage「账号安全」卡
（Dialog 三输入：原密码/新密码/确认）。

前端只校验「非空 + 两次一致」，长度/复杂度策略留在后端——两边重复实现会不一致。

### 顺带：API 方法对账工具

`.scratch/api_method_scan.py`：抽取后端全部 `@*Mapping`（含类级基路径拼接、
`{param}` 归一）与移动端全部 `apiGet/Post/Put/Delete` 调用（含 `request()`
自动补 `/api` 前缀、模板串 `${}` 双语义候选），做 verb × path 交叉比对。
负控：把 `apiPut` 改回 `apiPost` 能准确报出；修回后 **0 条可疑**
（136 调用 × 462 路由）。

### 验证

- `tsc -b --force` 绿、oxlint 0 错、`npm test` **81/81**（原 63 + 确认卡 7 + 会话合并 11）
- 产线实测：AI 对话（只读工具链/写操作超时/写操作批准/未知 404/会话往返）、
  改密码（错旧密码 400 + 正确 200 + 新密码可登录）、会话合并不丢数据

### 缺口五：推送深链 M97 的后端改动在移动端从未生效

M97 给 `PushDispatch.payloadOf` 补了 `path` 字段（`mobilePathFor` 权威映射），
注释里写「移动端 SW 早已消费 `data.path`」。**实际上 SW 从未读过它**——`push`
事件里只取 `title/message/eventType`，落地路径仍由本地 `deepLink(eventType)`
重算，且两表已经漂移：

| 事件 | 后端 mobilePathFor | SW deepLink（修复前） |
|---|---|---|
| ABNORMAL | `/m/abnormal` | `/m/alerts` ❌ |
| BACKTEST_DONE | `/m/lab` | `/m/track` ❌ |

即：用户点开「异动」推送落到告警页，点开「回测完成」落到策略观察页。

**修法**：
- SW 新增 `pickPath(data, eventType)`：**后端 `path` 优先**，缺失才回落本地表；
  只接受 `/m/` 开头的站内路径（推送体来自服务端，仍多一道前缀校验防外链）。
- 本地兜底表与后端对齐（ABNORMAL→`/m/abnormal`、BACKTEST_DONE→`/m/lab`）。
- `vite.config.ts` 的 `importScripts` 版本 `v=3` → `v=4`（片段不在 precache 清单，
  靠查询参数让 SW 更新可被发现；不递增的话浏览器会继续用旧片段）。

**新增跨端一致性测试** `tests/pushDeepLink.test.ts`：直接读 Java 源码与
`push-sw.js` 两份文件比对映射（不需要 JVM）。锁四件：两表逐项一致、SW 不引入
后端没有的事件、所有路径都在 `/m/` 下、`pickPath` 存在且做前缀校验。
负控：把 SW 的 `/m/abnormal` 改回 `/m/alerts`，测试准确报红。

### 守卫固化

两处缺陷（方法错配、深链漂移）都是「静态看不出来、只在运行时 405 / 跳错页」。
本轮把检测手段固化进 CI，避免同类问题再次静默：

- `scripts/dev/check-mobile-api-methods.py`（新，stdlib only）：抽取后端全部
  `@*Mapping`（含类级基路径拼接、`{param}` 归一）与移动端全部
  `apiGet/Post/Put/Delete`（含 `request()` 自动补 `/api`、模板串 `${}` 双语义），
  做 verb × path 交叉比对。`--check` 有可疑即 exit 1。
- `tests/pushDeepLink.test.ts`（新，4 例）：直接读 Java 源码与 `push-sw.js`
  比对深链映射，不需要 JVM。
- `.github/workflows/ci.yml` 的 mobile-tsc job：新增上述脚本步骤；同时把路径
  过滤从 `frontend/mobile/` 扩到含 `backend/stock-analysis-trading-adapter/`
  ——后端改 verb 时前端不会报错，只在运行时 405，所以后端改动也必须触发这条守卫。
