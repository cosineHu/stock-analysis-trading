# 零散端点缺口清尾总账（2026-11-12）

LIVE 48 中不属于「模拟盘 / 策略守护」两大未排期子系统的零散 25 条，
本轮逐条「真做 or 如实拒绝」处理完毕。收尾后基线（docs/upstream/unported-endpoints.md）
LIVE 48 → 24，剩余 LIVE 全部是模拟盘（15）/ 策略守护（8）/ 模拟盘执行通道（1）
——未规划子系统，不在本轮范围。

> **后续归账（同日）**：策略守护（Guardian）8 条 + `backtest/lab/report`
> 已于同日立项并真做（spec 见 `.scratch/guardian/`，契约登记
> docs/api-contract.md §2.15）——基线 LIVE 24 → **17**，剩余全部为模拟盘族。

## 判定原则

- **真做**：本仓已有等价数据面/计算面，接线即用；或纯内存计算可从本地数据
  现算（levels）。实现与上游的口径偏离在各类 javadoc 明示。
- **如实拒绝**：上游依赖本部署未接入的数据维度或未建的子系统。400「能力不存在」
  （BizException 未注册码缺省 400）+ 具名指明缺什么 + 给出可行替代路径；
  按 id 定位空集的语义用显式登记的 404（SOURCE-PKG-404）。零造数。
- **诚实空形**：上游语义本身允许「成功但无数据」的（levels 空标的、盘中订阅
  空租约），回 200 + 空形状而不是错误——前端对这些面有渲染分支，弹错反而失真。

## 逐条判定（25 条）

### 真做（18 条）

| 端点 | 判定 | 落点 |
|---|---|---|
| `market-recap/dragon-tiger` GET | 真做：fuyao 三榜聚合 + ticker 维表归一，本地分区定目标日、非交易日逐日回退 | `DragonTigerQryExe` + `MarketRecapTspController` |
| `market-recap/auction-benchmark` GET | 真做：fuyao 竞价名单 + 本地日K补三条真实收益（day0_oc/day0_pct/d1_pct，缺数 null 不造 NaN） | `AuctionBenchmarkQryExe` + `MarketRecapTspController` |
| `data/integrity` GET | 真做：读最近自检报告（无 → null「未自检」） | `IntegrityScanExe` + `DataIntegrityTspController` |
| `data/integrity/scan` POST | 真做：真扫描（分区缺失/parquet 损坏/行数漂移），job 异步 + job_id 轮询 | 同上 |
| `pipeline/adj-factor/run` POST | 真做：委托盘后管道同一条 `AdjustmentSyncExe.syncForPipeline`，job 单飞行（RUNNING 即 reused） | `PipelineTspController#runAdjFactor` |
| `backtest/mining/lock` GET | 真做（受管最小语义）：本部署挖掘 worker 由后端进程托管，held=有活 worker、force_releasable 恒 false、stale_after_seconds 仅契约形状 | `MiningLockTspController` |
| `backtest/mining/lock/recover` POST | 真做（幂等回显）：无跨进程陈旧锁可恢复 | 同上 |
| `stock-analysis/levels` GET | 真做：上游 levels.py 逐段移植（筹码压力支撑/枢轴/前高前低/布林/Keltner 三档/ATR 通道/缺口/斐波那契/整数关口共 11 组 + 带状序列）。指标现算偏差与 ETF/指数诚实空形见 `StockLevelsQryExe` javadoc | `PriceLevels`（domain）+ `StockLevelsQryExe` + `StockLevelsTspController` |
| `watchlist/prepare` POST | 真做：批拉日K（30 根窗口）落盘 → 逐标的 ready/no_data/failed；仅限已保存自选；ready 后重算 enriched | `WatchlistPrepareExe` + `WatchlistTspController` |

（market-recap 2 + integrity 3 + adj-factor 1 + mining-lock 2 + levels 1 +
watchlist 1 = 10 条「真做新增面」；上方表 9 行中 mining lock recover 与
data/integrity GET 合并行计，实际 10 条。）

### 如实拒绝（15 条，`CapabilityGapsTspController` 收敛面）

| 端点 | 状态 | 缺什么 / 替代路径 |
|---|---|---|
| `regime/history` `regime/states` `regime/phases` `regime/recompute` | 400 REGIME-501 | regime 状态机计算面未建（ADR-0007：挖掘链路 require_regime=false 恒定运行）；行情总览/个股分析不受影响 |
| `regime/mainline` | 400 REGIME-ML-001 | 主线轮动依赖 concept/industry rank 面（既有措辞沿用） |
| `rps/rotation` `rps/rotation-analyze` | 400 RPS-501 | 行业/概念维度表与成分映射未建；个股相对强度可用因子页 RPS 因子替代 |
| `sector-rotation` | 400 SECTOR-501 | 板块成分映射未建 |
| `backtest/lab/report` | ~~400 LAB-501~~ → **真做**（同日 Guardian 轮）：聚合只读视图，撤占位 |
| `ext-pages/{}/bundle.js` GET | 400 EXT-PAGE-501 | 扩展页运行时包机制未建；清单恒为空，正常路径不可达 |
| `extension-packages` POST | 400 EXT-PKG-501 | 扩展包安装链未建（GET 列表族已在 SettingsTabsTspController 诚实空表） |
| `custom/source-packages/{}/manage` POST | **404 SOURCE-PKG-404** | 空集按名定位（ErrorHttpStatus 显式登记——未登记码缺省 400 会偏离「不存在」语义） |

### 诚实空形（2 条，同在 `CapabilityGapsTspController`）

| 端点 | 响应 | 理由 |
|---|---|---|
| `intraday/subscriptions/{}` PUT | 200 `{lease_seconds: 0}` | 租约面无需求登记表可写；轮询按配置运行，前端把 0 当「无增量供给」继续用快照面——比错误提示更接近真实 |
| `intraday/subscriptions/{}` DELETE | 200 `{status: "released"}` | 无租约可撤销，幂等成功 |

### `data/integrity/repair` POST（1 条）

400 INTEGRITY-501：逐日精准回补（repair_daily）子系统未建，指明替代路径
（重跑盘后管道整段补齐）。归在 data-integrity 真做族内单列。

## 实现偏离登记

1. **levels 指标现算**（`PriceLevels` javadoc）：上游日K存储自带预计算指标列
   （ma20/atr_14/boll_upper…），本仓 enriched 表只有基础面列 → 读取侧用同
   公式现算（均线滚动均值、布林 ddof=1、ATR=EWM(alpha=1/14, adjust=False)）。
2. **levels 样本窗口**：上游取 days×2 个日历日（≈1.4×days 交易日），本仓
   分区即交易日，按 days 个分区取整——更贴「计算样本天数」字面义。
3. **levels 资产分流**：ETF/指数无 enriched 日K 分区（挖掘链路另库维护的
   表无 turnover_rate 列，chip 模型必需）→ 上游空数据同款诚实空形
   （HTTP 200 + 全空 levels + summary=无数据），不造数。
4. **mining lock 受管语义**：上游锁面为跨进程文件锁（stale/force-release
   可用）；本部署单进程托管 worker，无锁文件可争用 → held=活 worker 存在、
   recover 幂等回显、force-release 拒绝并指向 cancel-run 替代路径。

## 测试锚

- `PriceLevelsTest`（domain，7 用例）：枢轴公式、布林恒价塌缩、ATR EWM 递推
  （恒 TR + 宽幅末根）、sr POC strong/medium 上限、整数关口 1% 距离下限与
  %g 标签、坏行不产非有限值。
- `AuctionBenchmarkQryExeTest`（4 用例）：三条收益数值口径、**缺数必须 null
  不许 NaN**（曾把 double[] 哨兵 NaN 原样装箱，这里锚死回归）、无 key 三态、
  回退窗口恒空 no_data。
- `DragonTigerQryExeTest`（4 用例）：三榜聚合 + ticker 归一、周六 caller-error
  回退（fallback_prev）、无 key、上游空。
- `ScatteredCloseoutFlowTest`（start，14 用例）：levels 越界 400/空形 200
  逐键、能力缺口族逐码状态语义（REGIME/RPS/SECTOR/LAB→400、SOURCE-PKG→404）、
  订阅租约空形、mining lock 形状、prepare 形状门 + 自选白名单 + 端到端诚实
  状态、integrity 报告/自检 job 落盘/repair 拒绝、adj-factor job 形状。

## 同日补遗（2026-11-12 晚）

- Guardian 真做后基线 LIVE 24 → 17；`guardianDrop` 契约错位修正
  （`DELETE /guardian/{id}` → 上游同款 `POST /guardian/{id}/drop`）后 17 → 16。
- 模拟盘（paper）族立项真做（`.scratch/paper/`，checkpoint §六）：
  PaperTspController 22 路由 + 执行通道 5 形状具名拒绝（PAPER-EXEC-501）。
  **基线 LIVE 16 → 0（清零）**，`unported-endpoints-report.py` 复核 0 条。
