# testfix —— golden 对拍模块（§12.6，M2 起强制）

独立 Maven 模块（在 reactor 内、**不进生产 jar**：start 不依赖本模块，无 main 代码）。
职责：同一份 fixture 双跑「TSP Python 产物 vs Java 实现」，逐列容差比对——
任何口径漂移在 PR 阶段被拦截（spec: m2-indicators-screener Testing Decisions S4）。

## 组成

| 件 | 位置 | 说明 |
|---|---|---|
| fixture 生成脚本 | `scripts/testfix/generate-fixtures.py`（仓库根） | 从真实 TSP 数据切片 + 真跑 vendored compute_enriched 产指标期望；显式动作，CI 不跑 Python |
| 期望 fixture（入库） | `src/test/resources/fixtures/` | seed（kline/adj_factor/instruments）+ expected（enriched 15 列 + indicators 计算态列）+ manifest.json |
| 比对 runner | `src/test/java/.../GoldenCompare.java` | 列发现（以期望 schema 为准）+ (symbol,date) 行键 + 浮点相对容差 + NaN/null 等价 + 可读差异报告 |
| golden 测试 | `EnrichedBaselineGoldenTest` 等 | 见下 |

### 当前测试面（票01 + 票02）

- `GoldenCompareTest`：runner 规则单元测试（容差/NaN/键覆盖/差异报告/可配）。
- `EnrichedBaselineGoldenTest`：enriched 15 基础列**直通**对拍——在真实 TSP 产物上
  端到端验证 runner 自身（含注入漂移必须失败的反向证明；quote_ts 全 null 形态覆盖
  NaN≡null 等价）。
- `ForwardAdjustmentGoldenTest`：M1 `ForwardAdjustmentCalculator`（票14）对拍 TSP
  enriched 的前复权 OHLC + raw/volume/amount 直通列（种子含 600519.SH 两次除权等
  ≥10 个窗口内除权事件）。
- `ConsecutiveLimitUpGoldenTest`：domain `LimitStreakCalculator`（票02 上收，联动
  M1 `PriceLimits`）重推导 TSP enriched 的 consecutive_limit_ups/downs（除权日参考价
  切换、±0.005 触板容差、主板 ST 5% 历史口径、窗口头部继承段跳过——详见测试 javadoc）。
- `TrendBasicIndicatorGoldenTest`（票02）：domain `TrendBasicIndicatorCalculator`
  对拍 **vendored compute_enriched 真跑产出**的指标期望切片（expected/indicators/）：
  ma5/10/20/30/60、vol_ma5、vol_ratio_5d、change_pct 逐列逐行（20 标的 × 241 个
  交易日分区，共 4684 行——各标的实际行数因停牌缺口少于 241；含窗口头部 null
  ramp-up 锚定）。注入漂移必须失败的反向证明在 `GoldenCompareTest` /
  `EnrichedBaselineGoldenTest`（runner 级），本测试不重复。

turnover_rate（依赖当时流通股本）、其余指标族（macd/rsi/boll/kdj/atr/…）与
26 个 builtin 策略信号随 M2 后续票落地对拍。

- `BacktestGoldenTest`（M4 票01）：domain `backtest` 纯 Java 撮合引擎对拍 vendored
  TSP engine.py **两条 matrix-native 生产路径**（independent=mode full /
  portfolio=mode position）。fixture 为合成面板 `backtest/panel`（10 标的 × 250 交易日，
  构造涨停一字禁买（含锁标志在但四价不一致对照）、跌停一字禁卖挂 pending_exit 次日
  续卖、停牌拒单（零量四价同价 + 缺行情行）、当日卖出禁当日回买、open_t+1 vs close_t、
  费用/滑点（fees_pct 回退与 commission+stamp 拆分）、风控退出、max_hold、
  槽位/敞口/现金三重闸、score_weight），由
  `generate-fixtures.py --backtest-only`（generate_backtest_fixtures.py）驱动 vendored
  引擎真跑产 expected（`backtest/expected/<case>/`，4 案例）。对齐 = trades 逐笔 +
  净值/回撤曲线 + per-symbol + stats 扁平化逐值（statistics_ms/market_matrix_bytes 剔除）；
  蒙卡 p50/p95 逐值对拍依赖 domain `NumpyPcg64`（numpy PCG64 随机流逐位复刻，
  固定种子 42，参考序列锁定于 NumpyPcg64Test）。运行需本机 Python 依赖 duckdb
  （engine.py import 链经 tickflow.repository 拉入；仅生成期需要，CI 不跑 Python）。

- `DerivedIndicatorGoldenTest`（M4 票04）：domain `DerivedIndicatorCalculator`
  对拍 expected/indicators 扩展的派生族 16 列（momentum_5..60d、ema5..60、
  annual_vol_20d、amplitude、prev_close、vol_ma10、high_60d/low_60d）：
  momentum 分母 = close.shift(N)、EMA 种子 = 首个复权 close、annual_vol_20d
  首个非 null 在第 21 行（首行收益 null 污染 20 日 std 窗）、high/low_60d =
  close（非 high/low 价）60 日滚动极值（含当日）——warmup 期 null 逐列锚定；
  种子/分母/窗口边界另有 emaSeed/momentumDenominator/highLowWindow 锚点测试
  （用前复权重放序列独立复核）。fixture 由 `--indicators-only` 再生成（38 列）。

## fixture 再生成（显式动作）

```bash
python scripts/testfix/generate-fixtures.py            # 全量再生成（默认读 D:/MyCode/PycharmProjects/tick-stock-panel/data）
python scripts/testfix/generate-fixtures.py --tsp-data <TSP数据目录>
python scripts/testfix/generate-fixtures.py --indicators-only   # 只（重）算指标期望：输入=已入库 fixtures，不动票01 切片
```

- 依赖：pyarrow + polars + pydantic-settings（vendored pipeline 依赖链，缺失即中止——
  指标期望无法从落盘产物切片，必须真跑 compute_enriched）。
- **何时再生成**：上游 TSP checkpoint 掐进后（数据窗口前滚）、涨跌停/复权/指标等口径
  变更、或种子形态需求变化。生成后 `git add` 整个 `fixtures/` 目录随 PR 提交，并在 PR
  描述说明原因（fixture 更新是显式动作，CI 永不重新生成）。
- 脚本内置复核：切片必须能被「seed + 因子 + 名称」按比对口径重推导（键集/直通列/
  前复权/连板计数），且指标期望重算的 15 列基础列与真实落盘切片逐值一致——
  复核不过即中止，上游口径漂移在生成阶段就暴露。

### 期望产物来源（决策记录）

- 15 列基础列：真实 `kline_daily_enriched` 分区**本身就是 vendored TSP 流水线的落盘
  产物**（external/tick-stock-panel/backend/app/indicators/pipeline.py，以其锁定依赖
  版本计算）——切片真实产物（CI 零 Python 依赖）。
- 计算态指标列（票02 起）：不落盘、无法切片——真跑 vendored `compute_enriched`
  （输入 = seed kline + adj_factor，与 Java 侧同一份）生成 `expected/indicators/`，
  并交叉复核重算基础列 == 真实落盘切片（证明重算语义与落盘语义一致）。
  **冷启动口径**：TSP 源数据 kline_daily 恰始于种子窗口首日（2025-09-08，无窗口前
  历史可作 warmup），期望与 Java 同为冷启动计算——窗口头部 null（maN 窗口未满等）
  本身是 golden 的一部分（窗口首行连板计数均为 0 佐证落盘亦为冷启动）。增量
  warmup/续算一致性由 domain 不变量测试（TrendBasicIndicatorIncrementalTest 等）
  承担，不依赖 golden。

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

- `pipeline.py`：repo tick-stock-panel @ e9359c4fa77e ——
  票02 起计算移植逐段登记（见 docs/upstream/port-trace.yaml）：
  - `TrendBasicIndicatorCalculator`（compute_indicators 趋势/基础族 + filter_halt_days）：`ported`；
  - `LimitStreakCalculator`（compute_limit_signals 连板计数段 + price_limits.py）：`adapted`；
  - `EnrichedRow`（ENRICHED_STORAGE_COLS 15 列落盘口径）：`adapted`。
  票01 建立的读取侧对拍缝（EnrichedBaseline/ForwardAdjustment golden）语义镜像
  记载于各自测试 javadoc。
