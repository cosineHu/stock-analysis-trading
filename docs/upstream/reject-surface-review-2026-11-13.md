# 拒面清点评审（2026-11-13，基线清零后的「诚实拒绝/降级面」盘点）

> 背景：未移植端点基线已清零（LIVE 0 / DORMANT 0），vendor 前端调用的全部
> 端点已挂载。但其中约 15 处是**具名拒绝**（`*-501`，指明缺什么 + 替代路径）
> 或诚实降级面——用户点得到、有响应，但不是真做。本文逐条盘点，按「本仓
> 现有数据面能否支撑真做」分三档排序，供后续立项拍板。

## A 档：可真做（数据/执行面现成，按性价比排序）

| # | 拒面 | 端点 | 现成面 | 量级 |
|---|---|---|---|---|
| 1 | ✅ **已真做（2026-11-13 晚）** `AI-ANALYZE-501` ×3 | `POST /api/financials/analyze`、`/api/stock-analysis/analyze`、`/api/market-recap/analyze` | AI 基建齐全（`ModelFactory.isConfigured` / `Model.stream` / agents 提示词面 / `AiReportStore`），上游是「拼提示词 → LLM → 落报告」同构；前端是全站 AI 分析入口，**用户价值最高** | 中 |
| 2 | ✅ **已真做（2026-11-13 晚）** `PREF-501`（webhook-test） | `POST /api/settings/preferences/webhook-test` | `WebhookNotifyGateway` 在——向用户配置的 webhook 渠道发一条测试消息回执即可 | 小 |
| 3 | ✅ **已真做（2026-11-13 晚）** `WL-IMPORT-501`（仅 CSV） | `POST /api/watchlist/import-csv` | 纯本地解析 + `WatchlistExe.add`；`import-image`（OCR）保留拒绝 | 小 |
| 4 | ✅ **已真做（2026-11-13 夜）** `KLINE-501` ×2 | `POST /api/kline/repair_minute_gaps`、`/api/kline/sync` | `MinuteGapScanExe`（缺口扫描已在）+ `ParquetMinuteKlineRepository`（落库面在）+ `MinuteKlineQryExe.fetchAndPersist`（按日回源）；补 `MinuteGapRepairExe`（按日分组批量抓取 + 任务化 + 复查计数）即点亮，日线侧复用 `DailyKlineSyncExe` | 中 |
| 4b | ✅ **已真做（2026-11-13 深夜）** `minute_fill`（分钟级回测） | `POST /api/backtest/*` 参数闸 | 取数面随 #4 具备后，引擎侧全链补齐：`BacktestEngine` 分钟K细化（`MinuteFillLoader` 注入触发日分钟K——穿越参考线/`VWAP`、无数据诚实退日K）+ `exit_fill=signal_next_minute`（分钟收盘下穿触发线 → 下一分钟开盘，未穿越 pending + 次日开盘续卖，`sell_minute_trigger_fallback` 计数）+ `MinuteTriggerReference`（ma*_breakdown/dead_5_20 反解触发线，#388 剔除当根）+ 运行期闸门（Pro+ 能力 403 / 本地分钟K覆盖 400）。上游 golden 直移（`MinuteFillEngineTest` ×16 全绿）；`matching/entry_fill` 仍仅收 close_t/open_t+1；entry_price 逐格覆盖（分钟策略专用）仍不移植 | 大 |
| 5 | ✅ **已真做（2026-11-13）** `EXTDATA-501` 本地面全清 | `POST /api/ext-data/{id}/upload`、`/detect-fields`、`GET /{id}/series`、`POST /{id}/fix-symbol`、`GET /{id}/dimension-intraday`；timeseries 分区布局 | CSV 解析 + Apache POI 读 `.xlsx/.xls`（共用清洗/映射/落盘链）+ `timeseries/date=` 布局 + 板块等权分时（成分股 × 分钟K + 前收盘 ref + ffill + 市场对照线）。**仅剩**拉取调度器/密钥库（B 档） | 中 |
| 6 | ✅ **已真做（2026-11-13 夜）** `INTEGRITY-501` | `POST /api/data/integrity/repair` | `IntegrityScanExe` 扫描面已在（missing/corrupt 两类可判可修）；补 `IntegrityRepairExe`：按 (资产族, 日期) 重取当日日K upsert → 自动复检落新报告。前置校验 409（报告已变化）/400（无可修补）/403（日K能力缺失）；写入为 upsert 合并故不建备份目录。**与扫描面同宽**：snapshot/invalid/unconfirmed 三类与依赖表重算仍未做 | 中 |

## B 档：需外部条件或产品决策（暂不动）

| 拒面 | 阻塞点 |
|---|---|
| `FIN-501`（financials/sync） | ✅ **已真做（2026-11-14，checkpoint §十五）** `FinancialSyncExe`：扶摇财务四端点直连（FuyaoClient 补 balance-sheets/cash-flow-statements；income/indicators 本就在）+ `FinancialTableStore` 写面（动态 schema 全量覆盖 part.parquet + `_merge_report_history` 直移：覆盖/填空区分）；历史累积同步（存量只拉最新期/新标的补 8 期）+ metrics 指标链（income 反查披露期 → abilities 映射，bps 快照推导）+ shares 扶摇无股本→诚实空转；key 走 FuyaoKeyResolver 用户链（凭据决策既有：user_secrets→env→SYSTEM 池） |
| `REGIME-501` / `RPS-501` / `SECTOR-501` | REGIME-501 ✅ **已真做（2026-11-13 深夜，checkpoint §十三）** history/latest/states/phases/recompute 五端点——enriched 面板日聚合（上游 regime_builder.py 直移）+ 4 维评分五档 state（RegimeMath）+ 情绪周期六相全序重标（MarketPhase：EMA/确认切换/弱档否决）；index_pct 恒 0（无指数面）与 mainline 拒面保留为诚实边界。RPS-501 ✅ **已真做（2026-11-14，checkpoint §十六）** rotation + rotation-analyze——成分映射就是 ext-data 配置行维度字段（非独立数据源，踏勘纠偏），RpsRotationExe（上游 rps_rotation.py 直移）+ RpsSignals 五族信号 + AI 轮动流；无维度配置诚实空形。SECTOR-501 ✅ **已真做（2026-11-14，checkpoint §十七）** SectorRotationExe（上游 sector_rotation.py 直移）：全市场分钟K桶化聚合到板块（等权 + 成交额活跃度）+ rotation 梯队换血 + cross 0 轴翻转 + 资金流扩展列综合分 + 六维自动榜/自定义展示矩阵 + 排除名单与成员数上限；无数据明确 no_data/empty 状态不静默。STRATEGY-501 ✅ **信号级真做（2026-11-14，checkpoint §十八）** ai/test（连通性探测）+ custom-signals/ai/generate（NL→声明式信号定义，白名单校验闸门，不落盘回填表单）+ strategies/build 与 /build/stream（两步定义构建，NDJSON meta/delta/result|error）。架构适配：上游产 Python 源码走 sidecar 沙箱；本仓无 Python 执行面——产物为声明式定义，落盘走信号库 save 面即编译生效（通过校验必有验证手段）。ai/iterate ✅ **已真做（2026-11-14，checkpoint §二十三）**：其阻塞点（候选定义求值面缺席）经 §二十一 csg_ 求值面物化解除——上游 ai_iterator.py 有界闭环声明式适配（生成→回测证据→诊断→修改，单 entry 全市场面板真回测，rounds 即前端四列统计；产物 ai_{8hex} 草稿落信号库 enabled=false + research_only=true 不自动上线）。code/validate + code/save（C 档：Python 执行面缺席，部署形态差异永久拒） |
| `EXTDATA-501`（仅拉取调度器/密钥库） | ✅ **已真做（2026-11-14，checkpoint §十四）** 拉取族全链：`ExtPullService`（HTTP 拉取/响应提取/字段映射/鉴权三型注入/分页循环/date 一致性契约）+ `ExtSecretsStore`（secrets.json 0600 + env 兜底，脱敏存取）+ `ExtPullScheduler`（间隔制/固定时刻双模式，60s 分片轮询即时生效）+ 五路由（pull 配置/api-key/test/run/backfill 交易日逐日回补）；fanout 两级拉取保持拒绝（诚实边界） |
| `COMBO-501` | ✅ **已真做（2026-11-13 深夜，checkpoint §十二）** composite 策略执行语义全链：`CompositeStrategy`/`CompositeMerge`（entry 并/交 min_confirm、exit 来源投影 maxHold 封顶 250、score 排名归一加权——回测与选股同一口径）+ `CompositeStrategyStore` JSON 落档 + `GuardianCombinationExe` create（建议对 fail-closed/幂等/50 上限/基线旁路落）+ 回测/选股/守护轮换/策略目录四消费面接线 |
| `PAPER-EXEC-501` | **已于 2026-11-13 真做撤销**（checkpoint §八；5 路由真做） |

## C 档：部署形态差异，永久保留拒绝（不改）

| 拒面 | 理由 |
|---|---|
| `UPGRADE-GUARD-501` ×3 | 桌面应用升级守卫；本仓是服务端部署，无程序目录/归档概念 |
| `EXT-PAGE-501` / `EXT-PKG-501` | vendor 扩展页运行时包与扩展安装链（Python 沙箱形态，与本仓架构不兼容） |
| `MINING-LOCK-501`（force-release） | 有替代路径（对具体任务 cancel），语义上就不该有全局强释放 |
| `STRATEGY-501`（publish research_only） | research_only 策略是编译期内置，无「草稿→公开」状态机可迁 |

## 建议 / 收敛状态（2026-11-14 终局更新）

A 档含 4b 全部真做完毕：AI 分析三连、webhook-test、import-csv、KLINE ×2、
EXTDATA 本地面（含 Excel 与板块等权分时）、INTEGRITY repair、**minute_fill
分钟级回测撮合（含 `exit_fill=signal_next_minute` 触发出场）**。
A 档无残留余量。

**B 档实质清零（2026-11-14，checkpoint §十八）**：COMBO-501（§十二）→
PAPER-EXEC-501（§八）→ FIN-501（§十五）→ EXTDATA-501（§十四）→
REGIME/RPS/SECTOR-501（§十三/十六/十七）→ STRATEGY-501 信号级（§十八）
全部真做。ai/iterate 原列「外部依赖未接入」——实际经 §二十一 csg_ 求值面
物化解除了自身阻塞，已真做（§二十三）。剩余拒绝面均归一类：① C 档部署
形态差异（永久拒）——原「② 外部依赖未接入（ai/iterate 闭环、ai/save 的
sidecar 编译面）」仅剩 ai/save（C 档同列）。同日另补全 M6 验收线（HITL
确认回传 §十九 + vibe-trading MCP 挂载 §二十，不在拒面清单内）。
