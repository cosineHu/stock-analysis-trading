# M17 设计纪要：连板状态族 + 开盘啦形态 UI 增强

> 2026-11-19 起草；驱动：用户对标「开盘啦」App 四张截图（首页/龙虎榜/自选股/行情页）
> 逐域吸收评估后定向。评估结论：核心功能域（龙虎榜/竞价/天梯/情绪/题材轮动/复盘）
> 本仓已全部在位且活体（fuyao key 有效、三链当日数据验证通过），真缺口收敛为
> 「连板状态族」一处，其余截图亮点多为数据源缺（如实登记不吸收）。

## 一、承重前提（已复核）

| 前提 | 状态 |
|---|---|
| fuyao（扶摇/同花顺）key 可用 | ✅ 实测 `trading-days`/`dragon-tiger-list` 均 code=0，龙虎榜当日 87 条 |
| fuyao 龙虎榜响应字段 | 文档实测注记：`limit_reason/amount` 不返回；**无连板字段** → 连板状态必须本地推导 |
| `kline_daily_enriched` 连板序列 | ✅ `consecutive_limit_ups/downs` 逐日在盘（`ParquetEnrichedRepository.readPartitionAll`） |
| 概念标签 | ✅ fuyao 龙虎榜 item 自带 `concept_list`（[{name}]）——本仓 `stockItems` 未透传，需补 |
| 题材热榜成分 | ✅ `ext_gn_ths`（股票→同花顺概念映射表）+ ladder 涨停名单，前端可聚合 |
| 晋级率数据面 | ✅ enriched 今日 + T-1 两分区即可算（连板定义保证：今日 N 板股必然昨日 N-1 板） |

**不吸收项（数据源缺，零编造纪律下不造）**：板块/个股主力净额（fuyao 无资金流
端点）、机构增仓（financial 五表不含基金持仓）、尾盘抢筹（需盘口 tick，depth5 未接
入）、个股属性标签 融/游资/基金/北向（instruments_ext 空）、预测量能（TSP 无现成，
可后置自建）、快讯/明天炒什么/全球头条/大盘直播（媒体属性非结构化数据）。

## 二、票切分

### P1 后端·龙虎榜行连板状态 + 概念透传（`DragonTigerQryExe`）

响应行新增三字段（snake_case 直写 map，无 record 改动）：

- `concept_list`：fuyao item `concept_list[].name` 原样透传为字符串列表；缺 → null。
- `prev_boards`：昨日（T-1 分区）`consecutive_limit_ups`；T-1 分区缺 / 行不在盘 → null。
- `ladder_note`：合并今日+昨日的口径化标注（口径对齐开盘啦截图）：
  - 今日连板 ≥ 2 → `N连板`
  - 今日连板 == 1 → `首板`
  - 今日未板 && prev_boards ≥ 2 → `昨N连板`（断板暗示）
  - 今日未板 && prev_boards == 1 → `昨日首板`
  - 两分区都无数据 → null（不造）

实现：注入 `ParquetEnrichedRepository`；`resolveTarget` 后读今日 + T-1 两分区全市场
`symbol → boards` 映射（各一次 `readPartitionAll`，行内 O(1) 查找）。enriched 读面
fail-open：分区缺/读取异常 → 全行三字段 null（龙虎榜主数据不受影响，与上游
source_unavailable 降级同语义）。

### P2 后端·晋级率 promotion 块（`LadderOfficialExe`）

`/api/screener/limit-ladder` 响应加：

```
promotion: [ {from: 1, yesterday: 12, today: 5, rate: 0.4167}, ... ]
```

- 口径（**纯 enriched 自算，不混官方池**）：from=1..maxBoards-1；
  `yesterday` = T-1 分区 `consecutive_limit_ups == from` 计数；
  `today` = 今日分区 `== from+1` 计数；`rate = today/yesterday`，yesterday==0 → null。
  连板定义保证 today(from+1) ⊆ yesterday(from)，两值同源自洽。
- 与 tiers（官方池口径）可能微小出入——promotion 块 javadoc 注明口径独立。
- fail-open：T-1 分区缺 → promotion = []（空数组，非 null——前端零判断渲染空态）。

### P3 前端·RecapPage 龙虎榜增强（截图2 形态）

- `StockRow` 加 `ladder_note` 徽标（红系，位于名称后）+ 概念标签（前 2 个，slate 小标）。
- 榜头加「今日上榜数 N」（`stock_count`）。
- `api/recap.ts` 类型同步三字段。

### P4 前端·首页题材热榜卡 + 磁贴扩展（截图1 形态）

- 题材热榜卡：拉 `ext_gn_ths` 配置行（复用 ConceptPage 轻量列投影模式，staleTime
  5min）× ladder 涨停名单（`ladderApi.ladder()`）→ 客户端聚合「概念 → 今日涨停数」
  Top 3，形态 `热 | 概念名 | N个涨停`。双数据面任一空 → 卡片空态文案，不造。
- 第二行通用磁贴扩至 8 个：概念·行业 / 热力图 / 事件日历 / 连板梯队 /
  **龙虎榜**（新增，`/recap?tab=dragon`）/ 复盘数据 / ETF / 数据同步。
  RecapPage 支持 `?tab=` 初始段。

### P5 前端·自选股连板徽标（截图3 形态）

WatchPage 拉 ladder（staleTime 60s）→ `symbol → {boards, sealed_status}` 映射；
涨停行加 `N板` 徽标、炸板行加 `炸` 徽标。零后端改动。

### P6 前端·首页情绪卡晋级率行（消费 promotion）

EmotionStrip 徽章行加 `2板晋级 NN%`（promotion from=1 的 rate；null → 不渲染）。
数据源同 P4 的 ladder 拉取（共用一个 query）。

## 三、红线与纪律

- 零编造（ADR-0003）：三字段/晋级率缺料一律 null/空数组，不补零不推测。
- 不荐股红线：ladder_note 是事实标注（昨日/今日连板状态），无评分无倾向。
- 晋级率是统计呈现，不回流校准（M16-P3 同纪律）。
- 前端验收用 `npm run build`（tsc -b），非 `--noEmit`。

## 四、验证

- 后端：`DragonTigerQryExeTest` 扩展（concept 透传/prev_boards/ladder_note 四形态/
  enriched 缺分区 fail-open）；`LadderOfficialExeTest` 扩展（promotion 手算/空昨日）。
  `cd backend && ./mvnw -pl start -am -Dtest=... test`；infra 改动后 install。
- 前端：`cd frontend/mobile && npm run build`。
- 活体：重启 8080 → dragon-tiger 行断言 ladder_note 与今日天梯一致性（华东重机
  昨4连板等）、limit-ladder promotion 与 tiers 手算对照；移动端首页/复盘页/自选页
  GUI 走查。
- 文档：`api-contract.md` 两端点新字段；checkpoint 补记九十。
