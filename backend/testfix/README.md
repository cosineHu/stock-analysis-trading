# testfix —— golden 对拍模块（§12.6，M2 起强制）

独立 Maven 模块（在 reactor 内、**不进生产 jar**：start 不依赖本模块，无 main 代码）。
职责：同一份 fixture 双跑「TSP Python 产物 vs Java 实现」，逐列容差比对——
任何口径漂移在 PR 阶段被拦截（spec: m2-indicators-screener Testing Decisions S4）。

## 组成

| 件 | 位置 | 说明 |
|---|---|---|
| fixture 生成脚本 | `scripts/testfix/generate-fixtures.py`（仓库根） | 从真实 TSP 数据切片；显式动作，CI 不跑 Python |
| 期望 fixture（入库） | `src/test/resources/fixtures/` | seed（kline/adj_factor/instruments）+ expected（enriched 15 列）+ manifest.json |
| 比对 runner | `src/test/java/.../GoldenCompare.java` | 列发现（以期望 schema 为准）+ (symbol,date) 行键 + 浮点相对容差 + NaN/null 等价 + 可读差异报告 |
| golden 测试 | `EnrichedBaselineGoldenTest` 等 | 见下 |

### 当前测试面（票01）

- `GoldenCompareTest`：runner 规则单元测试（容差/NaN/键覆盖/差异报告/可配）。
- `EnrichedBaselineGoldenTest`：enriched 15 基础列**直通**对拍——在真实 TSP 产物上
  端到端验证 runner 自身（含注入漂移必须失败的反向证明；quote_ts 全 null 形态覆盖
  NaN≡null 等价）。
- `ForwardAdjustmentGoldenTest`：M1 `ForwardAdjustmentCalculator`（票14）对拍 TSP
  enriched 的前复权 OHLC + raw/volume/amount 直通列（种子含 600519.SH 两次除权等
  ≥10 个窗口内除权事件）。
- `ConsecutiveLimitUpGoldenTest`：M1 `PriceLimits` 重推导 TSP enriched 的
  consecutive_limit_ups/downs（除权日参考价切换、±0.005 触板容差、主板 ST 5%
  历史口径、窗口头部继承段跳过——详见测试 javadoc 的口径镜像说明）。

turnover_rate（依赖当时流通股本）与计算态指标列（ma/macd/rsi/…）随 M2 后续票
落地对拍；26 个 builtin 策略信号逐标的比对亦随后续票扩展。

## fixture 再生成（显式动作）

```bash
python scripts/testfix/generate-fixtures.py            # 默认读 D:/MyCode/PycharmProjects/tick-stock-panel/data
python scripts/testfix/generate-fixtures.py --tsp-data <TSP数据目录>
python scripts/testfix/generate-fixtures.py --cross-check   # 额外调 vendored compute_enriched 复核（需 polars 环境）
```

- 依赖：pyarrow（`--cross-check` 额外需要 polars + pydantic-settings，缺失自动跳过）。
- **何时再生成**：上游 TSP checkpoint 掐进后（数据窗口前滚）、涨跌停/复权等口径变更、
  或种子形态需求变化。生成后 `git add` 整个 `fixtures/` 目录随 PR 提交，并在 PR 描述
  说明原因（fixture 更新是显式动作，CI 永不重新生成）。
- 脚本内置复核：切片必须能被「seed + 因子 + 名称」按比对口径重推导（键集/直通列/
  前复权/连板计数），复核不过即中止——上游口径漂移在生成阶段就暴露。

### 期望产物来源（决策记录）

TSP `compute_enriched` 直接调用需要 polars + pydantic-settings 等依赖链，不在本仓库
Python 基线内；而真实 `kline_daily_enriched` 分区**本身就是 vendored TSP 流水线的
落盘产物**（external/tick-stock-panel/backend/app/indicators/pipeline.py，以其锁定
依赖版本计算）。故期望 fixture = 真实产物切片（比本机临时环境重算更忠实、CI 零 Python
依赖）；`--cross-check` 保留直接调用路径供具备 polars 环境时复核，也是 M2 后续票
「计算态指标列」期望值生成（无法从落盘产物切片）的接入点。

### 种子构成（~20 标的 × ≤250 交易日，覆盖形态）

见 `fixtures/manifest.json` 的 symbols 注记：主板/创业板(300xxx)/科创板(688xxx)/
北交所(920xxx.BJ, 30% 涨跌幅)、ST 与 *ST（含 2026-07-06 前主板 5% 历史口径窗口、
22 天连板）、非 ST 长连板（14/16 天）、停牌缺口（窗口内缺失 17~43 个交易日）、
窗口内除权事件（≥10 个，600519.SH/920982.BJ 各两次）。北交所现为 920 段代码
（真实数据无 43xxxx/83xxxx 存量）。

## CI 语义

`./mvnw -B test` 照常跑本模块（fixture 已入库，无 Python/无网络依赖）。
可配项（system property）：

| 属性 | 默认 | 说明 |
|---|---|---|
| `testfix.golden.tolerance` | `1e-9` | 浮点相对容差（另设 1e-12 绝对下限容纳近零噪声） |
| `testfix.golden.max.diffs` | `20` | 断言消息中报告的前 N 条差异 |

## port-trace

- `pipeline.py`（compute_enriched / _apply_adj_factor / compute_limit_signals /
  filter_halt_days）：repo tick-stock-panel @ e9359c4fa77e —— 本票仅建立对拍缝，
  `adapted` 语义镜像记载于上述测试 javadoc；计算移植随 M2 后续票登记。
