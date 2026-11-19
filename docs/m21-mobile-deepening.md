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
