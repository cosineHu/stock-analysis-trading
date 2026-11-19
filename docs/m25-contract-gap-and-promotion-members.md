# M25 契约补齐与晋级/断板明细

> 状态：**已实施**（2026-11-20）。承接 M17（连板状态族）/ M18（四价触达）/ M19（窗口口径）
> 三票——它们落地时只有 app 层单测，FlowTest 契约层零断言。本轮补契约并顺手挖出
> 一个从 M18 起就潜伏的**线上 500 缺陷**。

## 一、为什么做这一轮

M24 收官后扫描「M17/M18/M19 新增后端面 × 测试覆盖」得到：

| 新面 | 单测 | FlowTest | 后果 |
|---|---|---|---|
| `promotion`（连板晋级率） | ✅ ScreenerLadderAssemblerTest | ❌ 零 | 序列化键名/空态形状未被锚定 |
| `four_price`（四价触达） | ✅ DecisionSignalExeTest | ❌ 零 | **线上 500 未被发现** |
| 龙虎榜行级三字段 | ✅ DragonTigerQryExeTest | ❌ 零 | WireMock 全栈取数链未验证 |

单测测的是纯函数，绕过了 JSONB 序列化 / SQL / HTTP 三层。缺 FlowTest 就等于这
三层无覆盖——本轮验证了这一点：补测试的第一个动作就撞出一个真 bug。

## 二、发现的缺陷（M18 遗留，非本轮引入）

### 缺陷：`GET /api/decision-signals` 对任何非 buy 信号返回 500

**根因链**：

1. `HorizonEval` 的 `@JsonProperty("four_price") Map fourPrice` 组件在 null 时被
   Jackson 序列化成 `"four_price": null` 写进 `eval_Nd` JSONB。
2. JSONB 里的 `null` 是**字面量 null，不是 SQL NULL**。
3. `collectFourPrice()` 的 `h.json::jsonb -> 'four_price'` 提取出 JSONB 字面量 null，
   `WHERE v.fp IS NOT NULL` **判真**（不是 SQL NULL）。
4. Jackson 把字面量 `null` 反序列化成 Java `null`，`fourPriceStats()` 遍历
   `b.get(...)` → NPE → 整个列表接口 500。

**触发面**：`watch` / `hold` / `sell` 信号的 `four_price` 恒 null，只要有 eval 回填
就会写这个键。也就是说**信号面一旦有非 buy 的真实数据，列表页必炸**。本部署 AI
报告稀疏所以此前没撞上；补 FlowTest（用 watch 信号做对照）第一个用例即复现。

**修复（三层，各自独立有价值）**：

1. **源头**：`four_price` 组件级 `@JsonInclude(NON_NULL)` —— 契约本就是「缺 = 键缺」，
   null 键本不该写。**只作用于该组件**，不能用 record 级注解（会连 `hit: null` 一起
   吞掉，破坏 watch 无方向的既有契约）。
2. **查询**：`jsonb_typeof(v.fp) = 'object'` 替代 `IS NOT NULL` —— 即便历史数据里
   已有 null 字面量，也不再被选中。老数据无需迁移。
3. **聚合**：`blocks.stream().filter(b -> b != null && !b.isEmpty())` —— 防御性兜底，
   统计口径不该因单块损坏而整体 500。

三层都留是有意的：源头防新增、查询清存量、聚合兜奇形。

### 缺陷：`promotion` 丢掉「高位板集体断板」

原实现 `maxFrom = 今日最高板 - 1`。若昨日 5 板股今日**全部断板**（今日最高只剩
首板），`promotion` 返回空数组——「高位板集体断板」这个退潮期最关键的信号被静默
吞掉。

**修复**：`maxFrom = max(昨日最高板, 今日最高板 - 1)`；今日无任何连板但昨日有 →
逐层 `today=0 / rate=0.0`（这是「全断」的**事实**，不是缺数据）；只有昨日侧无基准
（昨日分区缺 / 昨日无连板）才返回空数组。

## 三、promotion 增成员明细

原 `promotion` 每行只有计数，看不出**谁**晋级、**谁**掉队。而断板名单是复盘最
关键的一列——`tiers` 只列今日在板的（涨停池 + 炸板池），昨日涨停今日中断的标的
在官方模式下靠 `failedRows` 补，本地模式下完全不可见。

行级新增两键：

```json
{ "from": 2, "yesterday": 3, "today": 1, "rate": 0.333,
  "promoted": [{ "symbol": "600001.SH", "name": "某某股份" }],
  "broken":   [{ "symbol": "600002.SH", "name": null },
               { "symbol": "600003.SH", "name": "另一只" }] }
```

- 切分依据：昨日 `from` 板成员 → 今日连板数是否 == `from+1`。严格连续口径保证
  今日 N+1 板 ⊆ 昨日 N 板，所以「今日不是 N+1 板」即断板，无中间态。
- symbol 升序；`name` 由调用方批量回填（`instruments.namesBySymbol` 一次查表，
  与 tiers 的 name 兜底同源），维表缺名 → null 不造名。
- 保留三参重载：既有调用点零改动；仅 promotionRows 内部与 QueueExe 用四参。

## 四、测试

### 单测（app 层）

`ScreenerLadderAssemblerTest` 13 例（+3）：
- `promotionHandlesZeroYesterdayAndEmptySides` 扩展：今日侧空 → 「全断」事实而非空数组
- `promotionKeepsHighRungWhenAllBroken`：昨日 5 板今日全断 → 5 层俱在
- `promotionSplitsPromotedAndBrokenMembers`：晋级/断板切分 + 升序 + nameOf 解析

### FlowTest（start 层）

**`DecisionSignalFlowTest`**（+1 例，5 例全过）：四价触达契约
- `eval_1d` 跳空未覆盖 → `entry_touched=false`，且 `stop_hit`/`first_touch` 键缺
- `eval_3d` 目标1 偏移 2 命中；target2 缺价 → 键缺（不造 false）
- watch 信号 `four_price` 整键缺；`stats.four_price` 三率 + 纯计数不回流权重
- **此用例同时是 500 缺陷的回归防护**

**`ScreenerApiFlowTest`**（+1 例，20 例全过）：`limitLadderPromotionRowsContract`
- 每行六键俱在（前端零判断）；分母 0 → rate=null；晋级名单命中；历史日无基准 → `[]`
- `direction=down` 同样透出 promotion 块

**`MarketRecapDragonTigerFlowTest`**（新建，5 例全过）：龙虎榜 HTTP 面
- 行级三字段全栈（WireMock fuyao → SYSTEM 池 key → X-api-key）
- 三种连板形态：连续 3 板 / 昨 2 连板断板 / 3 天 2 板窗口口径
- `concept_list` 空数组 → null 键（不造空列表）；上游未给 → null 键
- 非交易日（code=1002）→ `state=fallback_prev` + `requested_date` 保留原请求日
- 上游全空 → `state=no_data`；非法 date → 400；未登录 → 401

## 五、移动呈现

- **LadderPage**：晋级率每行可展开，红底标签列晋级名单、灰底列断板名单，点进个股。
  附注「断板名单是复盘关键列——tiers 只列今日在板的」。
- **StockDetailPage**：信号卡增四价触达明细行——介入价是否触达、止损/目标触达日、
  首触顺序（止损先触 / 目标先触 / 同日双触 / 单边）。取最宽视野（10d > 5d > 3d > 1d），
  触达只增不减。
- **StockDetailPage** 全局统计补 `stop_first_ratio`（止损先行占比），此前后端已返回
  但前端未呈现。
- `api/decision.ts` 补全 `EvalBlock` / `FourPriceBlock` / `FourPriceStats` / `ActionStat`
  类型——此前 `stats` 是 `Record<string, unknown>`，类型面等于没有。

## 六、红线与口径

- **零编造（ADR-0003）**：断板/晋级是「昨日 N 板今日是否 N+1 板」的纯事实切分；
  未触达的项目**键缺**而非 false；断板名单缺名 → null 不造名；全断 → rate=0.0 是
  事实值不是推断值。
- **荐股红线**：四价触达统计纯计数呈现，不回流 Beta 权重、不自动校准；promotion 的
  promoted/broken 只是名单，无评分无排序建议。
- **旧数据兼容**：`four_price: null` 存量行由查询层 `jsonb_typeof` 过滤，无需迁移。
