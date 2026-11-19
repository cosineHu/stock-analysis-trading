# M18 设计纪要：决策信号四价触达族

> 2026-11-19 起草。候选来源：M17 纪要遗留（V33 已存 entry/stop/target_1/target_2
> 四价列，评估面只做方向判定）。M18 另一候选「DSA 评分-动作口径一致性 guardrail」
> 侦查确认 **V34 已全量落地**（scale 五档带 + CLAMP 夹分 + stop_backfilled 回填
> 标注 + 大盘上下文护栏 + guardrail_reason 留痕，见 DecisionSignalExe 头部常量族）
> ——无需再做，本纪要记录结案。

## 一、承重前提（已复核）

| 前提 | 状态 |
|---|---|
| V33 四价列 | ✅ `entry_price/stop_price/target_price_1/target_price_2` 在盘（可空） |
| eval_Nd JSONB | ✅ `{close, ret_pct, hit}`——加键零迁移（JSONB 向后兼容） |
| enriched high/low | ✅ 前复权 H/L 在盘（`ParquetEnrichedRepository` 15 列含 OHLC） |
| 数据面活性 | ⚠ `decision_signals` 现为 0 行（reports 22 行是大盘三时段日报，非个股分析报告；个股报告经 AiReportStore→extractFromReport→ReportScheduler 自动触发）——**评估面建好后数据流一到即自动激活**，空转态如实标注，不造样本 |
| 卖出方向四价 | ❌ DSA sell 信号的四价语义未侦查——不移植不臆造，**只做 buy** |

## 二、票切分

### P1 域·四价触达扫描（`DecisionSignalExe`）

`HorizonEval` 加第 4 字段 `@JsonProperty("four_price") Map<String,Object> fourPrice`
（null → JSONB 键缺省；旧数据读回兼容）。`evaluateOne` 在方向 hit 写入处，若
`action=buy` 且 stop/target_1 非空 → 扫描窗口 [基准+1, 视野日]：

- `entry_touched`：任一日 `low ≤ entry ≤ high`（**区间覆盖语义**——DSA entry 是
  「建议介入价」，上破/回落皆算触达，不猜方向最中性）
- `stop_hit` + `stop_day`：`low ≤ stop`（day = 触达日相对基准日的交易日偏移 1..N）
- `target1_hit/target1_day`、`target2_hit/target2_day`：`high ≥ targetN`
- `first_touch`：`"stop" \| "target1" \| "target2" \| "stop_then_target" \|
  "target_then_stop" \| "same_day"`——同日双触记 `same_day`（日内先后不可知，
  零编造不猜）；stop 先于 target = 风控先于盈利的关键区分
- **缺价不造 false**：entry 缺 → 键缺（false 是事实、缺是无数据，语义不同）
- 布局：一次收集窗口内各日 H/L（`readPartitionAll` 逐日，与既有 closeOf 同风格
  量级），判定纯函数 `fourPriceBlock(prices, entry, stop, t1, t2)` 可单测

### P2 统计·触达聚合（`stats()`）

repository 新增 `collectFourPrice()`（done 行 eval JSONB 的 four_price 块收集），
Exe 聚合：`target1_touch_rate / stop_touch_rate / stop_first_ratio / sample`——
**纯计数呈现，不回流 Beta 权重**（荐股红线同 M16-P3：事实统计不校准）。

### P3 契约与测试

- `api-contract.md`：eval_Nd 扩展键 + stats 四价块 + sell 不适用的口径注记
- FlowTest 扩展（`DecisionSignalFlowTest`）：四价各形态（stop 先行/target 达成/
  same_day/缺价跳过/sell 不扫）
- `DecisionSignalExeTest` 新建（app 层纯单测：fourPriceBlock 判定矩阵）
- 移动呈现**不加页面**：`listRecent` 已透 eval_Nd JSONB（前端自动可见），
  signals 恒空态时新页面也是空态——避免空转页面，信号面有真数据流后呈现自然可见

## 三、红线

- 零编造（ADR-0003）：缺价/缺数据如实缺键；same_day 不猜日内顺序；sell 四价不移植
- 不荐股红线：触达统计纯事实呈现，不回流权重不校准（V34 夹分护栏语义不受影响）
- 旧 eval 数据兼容：无 four_price 键的行读回 fourPrice=null，统计跳过不计

## 四、验证

- `cd backend && ./mvnw -pl stock-analysis-trading-app -Dtest=DecisionSignalExeTest test`
- FlowTest：`-pl start -Dtest=DecisionSignalFlowTest`
- 活体：signals 0 行 → stats 四价块 sample=0 如实空态（不造数）
- checkpoint 补记九十一 + 推送
