# M16 设计纪要：验证的深化（Deeper Verification）——回测的细分面、对照系与信号的批量回灌

> 状态：**四票已实施**（2026-11-19，P1-P4 全部落地；详见 checkpoint 补记八十七）。前置事实：M15 四票闭环（`21b73858cb`，
> 446/446 绿）；弱参考吸收评估（`706335c251`）编排 M16 = 吸收件 2（交易
> 细分诊断）+ 3（基准族）+ 1（信号回灌统计）——三件同属「让验证与判断
> 更真」公理，恰成一纪要。**起草时修正了吸收评估的一处前提**（勘误见
> `docs/upstream/absorb-eval-2026-11-19.md` §五）：指数日K数据面并非缺失，
> `kline_index_daily` 263 个分区在盘——P2 因此从「前置数据采集」缩水为
> 「装配层接线」。

## 一、断点诊断（数据面实证）

| # | 断点 | 证据（2026-11-19 实测） | 对应理念 |
|---|---|---|---|
| 1 | **回测只有一口锅**：35 字段 SimStats 全是全区间聚合——止损带是宽是窄、最大连亏多长、哪个月亏的，总收益数回答不了 | `SimStats.java:30-65`（无 by-exit-reason/连亏/分周期/回撤段）；`TradeRecord.java:9-12` exitReason 七值仅 javadoc 约定、字符串字面量散落引擎多处；grep 全仓 `by_exit_reason`/`max_consecutive_loss`/回撤区间 **0 命中** | 调参要有证据面：分解统计是策略迭代的直接输入 |
| 2 | **回测没有对照系**：`benchmark_curve` 恒空——但根因注释已过时 | `BacktestJobExe.java:562`「本地无指数日K数据面」；实测 `kline_index_daily` 263 分区在盘（2025-09-08→2026-11-17，单分区 596 行指数族）；`PaperMarketData.java:46` 早已消费 000300.SH | 收益真不真要看跟谁比；注释陷阱第三次实证（M14 策略双源、VT 涨跌停误报之后） |
| 3 | **指数数据面有真实缺口**：诚实呈现是硬需求不是装饰 | 上证族止于 **2026-09-04**；**2026-09-05→10-18 全表无分区**（同步断档约 6 周）；10-19 起分区仅深证族（399001/399006 全 263 在盘） | fail-open 曲线 + 对齐日指标 + coverage 披露缺一不可；不足即 null（DSA「样本不足不校准」同款纪律） |
| 4 | **信号命中无批量回灌**：screener_runs 留痕命中快照但无 eval 列，读面仅露当日；alerts 30 天清理；decision_signals 闭环只覆盖 M5 报告信号域 | `ScreenerQueryExe.java:23-26`（缓存日=当日）；`AlertEventPublisher.java:146-151`（30 天/5000 条惰性清理）；V33 + `DecisionSignalExe`（pending→eval_Nd→Beta stats 的完整骨架，但对象是单报告单 symbol） | M13-P2 是单快照人看；缺的是信号族批量命中率统计（系统性看） |

**公理线**：M13「判断可复盘」→ M14「验证可存续」→ M15「监控可闭环」→
M16「**验证可深化**」——回测有分解、有对照；信号命中可批量对账；统计
如实呈现、永不自动校准。

## 二、M16 设计：四票

### P1 交易细分诊断（VT 吸收件2；SimStats 装配层扩展，零引擎改动）

1. **ExitReasons 常量类收口**（域层）：七值 `signal / stop_loss /
   take_profit / trailing_stop / trailing_take_profit / max_hold / end`
   从 javadoc 约定转正为常量；引擎赋值点改引常量——**语义零变更**，只收口
2. **SimStats 四扩展**（装配处 `BacktestEngine.java:981-1110` 追加，撮合
   逻辑不动；原料已核在：portfolio 逐日 `EquityPoint(date,value,…)`,
   independent 退出日样本曲线，trades 带 pnlAmount/pnlPct/exitReason）：
   - `exitReasonStats`：按退出原因分解——`{reason, count, winRate,
     totalPnlAmount, avgPnlPct}`（止损/止盈/信号各占多少笔、各贡献多少盈亏）
   - `maxConsecutiveLoss`：最大连亏笔数（trades 时序单遍扫描）
   - `periodReturns`：月度收益表 `{period("2026-01"), returnPct}`——
     portfolio 用逐日净值差分；independent 用退出日样本曲线月度聚合
     （两种口径在字段说明如实标注 mode）
   - `drawdownSegments`：回撤区间列表 `{peakDate, troughDate,
     recoveryDate|null, depthPct}`（未恢复段 recovery=null 如实）
3. **payload 键**（snake_case，`BacktestJobExe.statsPayload` 投影）：
   `exit_reason_stats` / `max_consecutive_loss` / `period_returns` /
   `drawdown_segments`
4. **单测**：合成 trades/净值序列断言分解、连亏、月表、回撤段（含未恢复段）

### P2 基准族接线（VT 吸收件3；前置勘误后 = 纯装配层票）

1. **config 增可选 `benchmark`**（回测请求体），缺省 `000300.SH`
   （`PaperMarketData.BENCHMARK_SYMBOL` 同源先例）
2. **benchmark_curve 装配**：窗口∩指数覆盖逐日行 `{date, value(归一化至
   回测初始净值), close, name, symbol}`——键集对齐 vendor 契约
   （`external/tick-stock-panel/frontend/src/lib/api.ts:2030`）；指数读不到
   → 空表 fail-open（现契约维持）；`BacktestMarketView` 不动——装配层经
   `@Qualifier("parquetIndexKlineRepository")` 直读（`IndexDailyQryExe`
   既有范式）
3. **族指标**（stats 下，**仅 portfolio 模式**——independent 无逐日序列，
   算 beta 是臆造精度）：`benchmark_return` / `excess_return` / `beta` /
   `tracking_error` / `information_ratio` + `benchmark_coverage_days`
   （对齐日数，诚实披露）；**对齐日 < 20 → 全 null**；缺口日（表内断档）
   跳过不插值不造数；independent 模式曲线给、指标 null
4. **过时注释清理**：`BacktestJobExe.java:59-61` 与 `:562` 注释改写为真实
   语义（数据面在盘、fail-open 因覆盖缺口而非「无数据面」）
5. **测试**：装配层单测用 `@TempDir` 写 parquet fixture 验证归一化/对齐/
   缺口跳过/不足 null；FlowTest 维持无数据环境「空表 + null」诚实断言
   （现 `BacktestApiFlowTest:504` 锁空表——测试环境本就无指数数据，语义不变）

### P3 选股命中回灌统计（DSA 吸收件1 红线安全形态）

1. **V41 新表 `screener_hit_evals`**：`id / user_id / strategy_id /
   as_of DATE / symbol / horizon INT / base_close DOUBLE / eval JSONB
   {close, ret_pct, hit, excess_pct} / settled_at`；
   `UNIQUE(user_id, strategy_id, as_of, symbol, horizon)` 幂等 upsert；
   horizons `{1,3,5,10}` 对齐 decision_signals `HORIZONS` 先例
2. **`ScreenerHitEvalExe.settle()`**：扫 `screener_runs` 中 as_of ≤ 最新
   交易日 − max(horizon) 的行 → 展开 `result_snapshot` 命中清单逐 symbol
   → enriched 前向收益 + 指数同窗收益（直读 index repo，**不依赖 P2 的类**，
   只共享数据面）→ upsert；窗口行情缺失 → `no_base` 如实（V33 同语义）；
   `hit = ret_pct > 0`（多头入场方向判定，decision_signals buy 同款）；
   `excess_pct` = 前向收益 − 指数同窗收益
3. **`stats()`**：按 strategy × horizon 聚合 `n / hit_rate / avg_ret_pct /
   avg_excess_pct`；`screener_runs` 的 20 条 trim 不波及（evals 独立留存，
   对账原料=已结算行固化）
4. **触发与读面**：盘后管道步 `screener-hit-settle`（`index-daily-sync`
   之后）+ 手动 `POST /api/screener/hit-stats/settle`；读
   `GET /api/screener/hit-stats`（strategy/horizon 过滤）+ DISCLAIMER 行
   ——**统计呈现不构成策略优劣评价，不荐股**
5. **红线落地**：只统计不校准不加权——无任何权重写入面；样本少如实展示
   n，不做置信度修饰

### P4 移动呈现 + 助手工具

1. **BacktestPage RunDetail 扩展**：指标格补 `excess_return` /
   `information_ratio`（缺失如实 `—`）+ 退出原因分解卡（原因×笔数×胜率×
   盈亏）+ 连亏与月度紧凑行——窄面诚实原则维持
2. **ScreenerPage「命中统计」section**：策略×视野表（n/hit_rate/
   avg_excess）+ 手动结算按钮 + 免责行；空态如实「尚无结算记录」
3. **助手工具 `get_signal_stats`**：stats 薄封装 + 免责 note
   （M13-P3/M15-P4 同款目录模式）+ `dispatchable` 测试补名 +
   systemPrompt 引导行（「问『XX 策略历史命中怎么样』用 get_signal_stats」）

## 三、验收表

| 票 | 验收 |
|---|---|
| P1 | SimStats 装配单测绿（分解/连亏/月表/回撤段）+ payload 逐键 snake_case FlowTest 断言 |
| P2 | fixture 单测（归一化/缺口跳过/<20 null）+ FlowTest 空表诚实 + GUI 真数据发起回测看基准指标 |
| P3 | V41 迁移 + settle/stats FlowTest（幂等重跑 / no_base / 跨用户隔离）+ 手动端点真数据走通 |
| P4 | GUI 活体：回测详情新指标与分解卡可见；命中统计卡空态→结算后态；助手工具足迹零编造 |
| 全局 | `cd backend && ./mvnw test` 全绿；vendor 树 0-diff；推送（CI 权威门补跑仍待额度恢复，既定） |

## 四、明确不做（红线与边界）

- **自动校准/加权**（荐股红线推论，吸收评估既定）：stats 只呈现；
  DSA「样本不足不校准」吸收为「样本不足如实 null/标注」
- **AI 写监控规则 / 评分排行**（M15 既录，不重复展开）
- **independent 模式 beta/IR**：无逐日序列不做——臆造精度即造数；曲线可给
- **四价触达型 hit**：entry/stop/target 判定（decision_signals 已知缺口
  之一）另票，本纪要只做方向 hit
- **指数 enriched 独立表**：读时现算范式既有（`IndexDailyQryExe` 注释
  「省一表」），不落 `kline_index_enriched`
- **factor_attribution**：恒 null 另票接线，本纪要不动
- **指数数据面缺口修复**：上证族 2026-09-04 起断档 + 09-05→10-18 全表
  无分区，属上游同步链路面（tickflow index batch 疑似退化）——
  `DataStatusQryExe` 已有 status 如实呈现；修复属数据源域，M16 只登记
  不行动，但 P2 曲线/指标必须对缺口免疫

## 五、落位与依赖

- P1 独立先行；P2/P3 共享数据面（`kline_index_daily` 在盘）但代码互不
  依赖（P3 直读 index repo）；P4 依赖 P1-P3 产出键
- 注入范式：`@Qualifier("parquetIndexKlineRepository")`
  （`IndexDailyQryExe.java:36-41` 同款，三个同名 bean 靠 qualifier 区分）
- CI 权威门补跑：下月额度恢复统一执行（含 M14/M15/M16 全部改动）
- 上游断档登记：见 §四末条——待桌面数据页 status 复核后决定是否立数据源域修复票
