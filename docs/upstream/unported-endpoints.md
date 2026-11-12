# 未移植端点登记（vendor 有调用 · 后端无端点）

> **生成物**：`python scripts/dev/unported-endpoints-report.py` 覆盖重写，勿手改。

## 读法

| 分级 | 含义 | 处置 |
|---|---|---|
| **LIVE** | 有页面/组件真的调用，用户点得到 | 点下去 404。真缺口，按族排期或补「如实拒绝」占位 |
| **DORMANT** | 只在 `lib/api.ts` 登记、无调用方 | 当前不影响用户；一旦有页面接入即变 LIVE（埋着的雷） |

合计 **162** 条：LIVE 150 / DORMANT 12。

**「缺」的判定按 (方法, 路径) 二元组**。同一路径不同方法算不同端点——`GET /api/settings/preferences/{name}` 存在过，不代表 `PUT /api/settings/preferences/quote-interval` 存在；只比路径会把整族写开关判成「已实现」。

**判定纪律**：本表只登记「前端会发请求而后端没挂」的面，不判「该不该有」。是否排期取决于该子系统是否在 `docs/INTEGRATION-PLAN.md` 路线图内——不在册的族属「上游能力本仓暂无对应子系统」，不是漏移植。

## 按族汇总

| 族 | LIVE | DORMANT | 合计 |
|---|---|---|---|
| 设置项写开关 | 41 | 3 | 44 |
| 扩展数据表（Ext Data） | 16 | 1 | 17 |
| 模拟盘（Paper Trading） | 15 | 1 | 16 |
| 设置中心未移植项 | 13 | 0 | 13 |
| 策略守护（Guardian） | 8 | 1 | 9 |
| 财报数据面 | 8 | 0 | 8 |
| 复盘 | 5 | 0 | 5 |
| 市场环境（Regime） | 5 | 0 | 5 |
| 自选导入 | 4 | 1 | 5 |
| 升级守卫（Upgrade Guard） | 4 | 0 | 4 |
| 个股分析 | 3 | 0 | 3 |
| 挖掘锁（Mining Lock） | 3 | 0 | 3 |
| 数据完整性巡检 | 3 | 0 | 3 |
| K 线 | 2 | 1 | 3 |
| RPS 轮动 | 2 | 0 | 2 |
| 任务注册表 | 2 | 0 | 2 |
| 盘中流 | 2 | 0 | 2 |
| 策略构建流 | 2 | 0 | 2 |
| 策略管理 | 1 | 2 | 3 |
| 策略 AI 迭代 | 1 | 1 | 2 |
| 个股 AI 分析 | 1 | 0 | 1 |
| 其他 | 1 | 0 | 1 |
| 回测实验室（Lab） | 1 | 0 | 1 |
| 复权因子管道 | 1 | 0 | 1 |
| 扩展页面包（Ext Pages） | 1 | 0 | 1 |
| 数据 schema | 1 | 0 | 1 |
| 数据源插件包 | 1 | 0 | 1 |
| 板块轮动 | 1 | 0 | 1 |
| 模拟盘执行通道 | 1 | 0 | 1 |
| 财报 AI 分析 | 1 | 0 | 1 |
| 数据负载 | 0 | 1 | 1 |

## LIVE（有页面调用，点了就 404）

### 设置项写开关

| 端点 | 方法 | 调用方 |
|---|---|---|
| `settings/preferences/data-providers` | PUT | custom\source-packages\extension.tsx, pages\Onboarding.tsx, pages\settings\DataSources.tsx |
| `settings/preferences/data-source-job-timeouts` | PUT | pages\settings\JobTimeoutCard.tsx |
| `settings/preferences/minute-batch-compress` | PUT | pages\settings\JobTimeoutCard.tsx |
| `settings/preferences/daily-batch-compress` | PUT | pages\settings\JobTimeoutCard.tsx |
| `settings/preferences/minute-sync` | PUT | components\data\MinuteSyncConfig.tsx |
| `settings/preferences/pipeline-pull-types` | PUT | components\data\PipelineScopeConfig.tsx |
| `settings/preferences/pipeline-regime-enabled` | PUT | components\data\RegimeConfigCard.tsx |
| `settings/preferences/regime-batch-params` | PUT | components\data\RegimeConfigCard.tsx |
| `settings/preferences/realtime-quotes` | PUT | lib\useSharedMutations.ts |
| `settings/preferences/watchlist-groups-in-nav` | PUT | components\WatchlistGroups.tsx |
| `settings/preferences/quote-interval` | PUT | lib\useSharedMutations.ts, lib\useSharedQueries.ts |
| `settings/preferences/realtime-monitor` | PUT | custom\monitor\Page.tsx, pages\settings\Monitoring.tsx, pages\settings\System.tsx |
| `settings/preferences/assistant-auto-approve` | PUT | custom\assistant\ui\AssistantDrawer.tsx |
| `settings/preferences/assistant-mask` | PUT | custom\assistant\ui\AssistantDrawer.tsx |
| `settings/preferences/feishu-webhook` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/wecom-webhook` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/custom-webhook` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/email-smtp` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/webhook-test` | POST | pages\settings\Monitoring.tsx |
| `settings/preferences/wecom-bot` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/wecom-bot-toggle` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/webhook-enabled-default` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/webhook-default-channels` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/pipeline-schedule` | PUT | pages\Data.tsx |
| `settings/preferences/review-schedule` | PUT | custom\review\Page.tsx |
| `settings/preferences/review-push` | PUT | custom\review\Page.tsx |
| `settings/preferences/market-recap-prompt` | PUT | custom\review\Page.tsx |
| `settings/preferences/depth-polling-interval` | PUT | components\data\DepthConfigCard.tsx |
| `settings/preferences/limit-ladder-monitor` | PUT | pages\settings\Monitoring.tsx |
| `settings/preferences/limit-ladder-monitor/run` | POST | components\SealedBadge.tsx, pages\settings\Monitoring.tsx |
| `settings/preferences/depth-finalize-time` | PUT | components\data\DepthConfigCard.tsx |
| `settings/preferences/dashboard-layout` | PUT | components\dashboard\useDashboardLayout.ts |
| `settings/preferences/instruments-schedule` | PUT | pages\Data.tsx |
| `settings/preferences/enriched-batch-size` | PUT | components\data\EnrichedRebuildPanel.tsx |
| `settings/preferences/index-daily-batch-size` | PUT | pages\Data.tsx |
| `settings/preferences/daily-batch-symbols` | PUT | pages\settings\System.tsx |
| `settings/preferences/minute-batch-symbols` | PUT | pages\settings\System.tsx |
| `settings/preferences/backtest-worker-rss-limit` | PUT | pages\settings\System.tsx |
| `settings/preferences/watchlist-columns` | PUT | lib\watchlist-columns.ts |
| `settings/preferences/screener-result-columns` | PUT | lib\screener-columns.ts |
| `settings/preferences/mainline-filter` | PUT | pages\Regime.tsx |

### 扩展数据表（Ext Data）

| 端点 | 方法 | 调用方 |
|---|---|---|
| `ext-data` | POST | components\ExtDimensionAnalysis.tsx, components\analysis-shared.tsx, components\ext-data\CreateExtDialog.tsx 等 8 处 |
| `ext-data/{}/dimension-intraday` | GET | components\DimensionMembersDialogContent.tsx |
| `ext-data/{}` | DELETE/PUT | components\ext-data\EditExtDialog.tsx, pages\Data.tsx |
| `ext-data/{}/config/export` | GET | components\ext-data\ExtConfigTransfer.tsx |
| `ext-data/config/inspect` | POST | components\ext-data\ExtConfigTransfer.tsx |
| `ext-data/config/import` | POST | components\ext-data\ExtConfigTransfer.tsx |
| `ext-data/{}/upload` | POST | components\ext-data\ExtDataStatCard.tsx |
| `ext-data/{}/ingest` | POST | components\ext-data\ExtDataApiPanel.tsx |
| `ext-data/{}/series` | GET | lib\intraday-auction.ts, pages\Screener.tsx, pages\Watchlist.tsx |
| `ext-data/{}/pull` | PUT | components\ext-data\CreateExtDialog.tsx, components\ext-data\ExtDataPullPanel.tsx |
| `ext-data/{}/api-key` | GET/PUT | components\ext-data\ExtDataPullPanel.tsx |
| `ext-data/{}/pull/test` | POST | components\ext-data\ExtDataPullPanel.tsx |
| `ext-data/{}/pull/run` | POST | components\ext-data\CreateExtDialog.tsx, components\ext-data\ExtDataPullPanel.tsx, custom\concept-analysis\Page.tsx 等 4 处 |
| `ext-data/{}/backfill` | POST | components\ext-data\ExtDataPullPanel.tsx |
| `ext-data/detect-fields` | POST | components\ext-data\CreateExtDialog.tsx, components\ext-data\EditExtDialog.tsx |
| `ext-data/{}/fix-symbol` | POST | components\ext-data\ExtDataStatCard.tsx |

### 模拟盘（Paper Trading）

| 端点 | 方法 | 调用方 |
|---|---|---|
| `paper/overview` | GET | custom\paper\Page.tsx |
| `paper/account` | DELETE/POST | custom\paper\Page.tsx |
| `paper/settings` | POST | custom\paper\Page.tsx |
| `paper/orders` | GET/POST | custom\paper\Page.tsx |
| `paper/orders/{}` | DELETE | custom\paper\Page.tsx |
| `paper/trades` | GET | custom\paper\Page.tsx |
| `paper/nav` | GET | custom\paper\Page.tsx |
| `paper/stats` | GET | custom\paper\Page.tsx |
| `paper/rounds` | GET | custom\paper\Page.tsx |
| `paper/compare` | GET | custom\paper\Page.tsx |
| `paper/freeze` | POST | custom\paper\Page.tsx |
| `paper/auto_rules` | GET/POST | custom\paper\Page.tsx |
| `paper/auto_rules/{}/enabled` | POST | custom\paper\Page.tsx |
| `paper/auto_rules/{}` | DELETE | custom\paper\Page.tsx |
| `paper/arena/batch_create` | POST | custom\paper\Page.tsx |

### 设置中心未移植项

| 端点 | 方法 | 调用方 |
|---|---|---|
| `settings/tickflow-key` | DELETE | pages\Onboarding.tsx, pages\settings\Keys.tsx |
| `settings/onboarding/complete` | POST | pages\Onboarding.tsx |
| `settings/ai/sponsor-models` | GET | lib\sponsor-discount.ts |
| `settings/data-sources` | POST | components\Layout.tsx, pages\Dashboard.tsx, pages\Data.tsx 等 7 处 |
| `settings/data-sources/{}` | DELETE/GET | components\Layout.tsx, pages\Dashboard.tsx, pages\Data.tsx 等 7 处 |
| `settings/plugins/{}/install` | DELETE/POST | pages\settings\DataSources.tsx |
| `settings/plugin-key/{}` | DELETE | pages\settings\DataSources.tsx |
| `settings/sound-packs` | GET/POST | pages\settings\System.tsx |
| `settings/sound-packs/{}` | DELETE | pages\settings\System.tsx |
| `settings/emotion-score/config` | GET/PUT | components\dashboard\EmotionScoreConfigDialog.tsx |
| `settings/test_endpoint` | POST | components\EndpointTestDialog.tsx |
| `settings/switch_endpoint` | POST | components\EndpointTestDialog.tsx |
| `settings/sound-packs/{}/file` | * | lib\notificationSound.ts |

### 策略守护（Guardian）

| 端点 | 方法 | 调用方 |
|---|---|---|
| `backtest/guardian/overview` | GET | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/{}/adopt` | POST | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/{}/drop` | POST | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/{}/rerun` | POST | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/run` | POST | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/config` | GET/PATCH | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/combinations/scan` | POST | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/combinations/create` | POST | pages\backtest\StrategyGuardian.tsx |

### 财报数据面

| 端点 | 方法 | 调用方 |
|---|---|---|
| `financials/metrics` | GET | lib\useFinancials.ts |
| `financials/income` | GET | lib\useFinancials.ts |
| `financials/balance-sheet` | GET | lib\useFinancials.ts |
| `financials/cash-flow` | GET | lib\useFinancials.ts |
| `financials/shares` | GET | lib\useFinancials.ts |
| `financials/sync/{}` | POST | lib\useFinancials.ts |
| `financials/reports` | POST | lib\aiReportStore.ts |
| `financials/reports/{}` | DELETE/POST | lib\aiReportStore.ts |

### 复盘

| 端点 | 方法 | 调用方 |
|---|---|---|
| `market-recap/reports` | POST | custom\review\Page.tsx |
| `market-recap/dragon-tiger` | GET | custom\review\Page.tsx |
| `market-recap/auction-benchmark` | GET | custom\abnormal\Page.tsx |
| `market-recap/reports/{}` | DELETE/POST | custom\review\Page.tsx |
| `market-recap/analyze` | DELETE/POST | custom\review\Page.tsx |

### 市场环境（Regime）

| 端点 | 方法 | 调用方 |
|---|---|---|
| `regime/history` | GET | pages\Regime.tsx |
| `regime/states` | GET | pages\Regime.tsx |
| `regime/recompute` | POST | pages\Regime.tsx, pages\backtest\MiningWorkbench.tsx, pages\backtest\StrategyBacktest.tsx |
| `regime/phases` | GET | pages\Regime.tsx |
| `regime/mainline` | GET | pages\Regime.tsx |

### 升级守卫（Upgrade Guard）

| 端点 | 方法 | 调用方 |
|---|---|---|
| `upgrade-guard/status` | GET | pages\settings\System.tsx |
| `upgrade-guard/scan` | POST | pages\settings\System.tsx |
| `upgrade-guard/restore` | POST | pages\settings\System.tsx |
| `upgrade-guard/dismiss-report` | POST | pages\settings\System.tsx |

### 自选导入

| 端点 | 方法 | 调用方 |
|---|---|---|
| `watchlist/import-image` | POST | components\WatchlistImportDialog.tsx |
| `watchlist/import-csv` | POST | components\WatchlistImportDialog.tsx |
| `watchlist/import-codes` | POST | components\WatchlistImportDialog.tsx |
| `watchlist/prepare` | POST | lib\useWatchlistPrepare.ts |

### 个股分析

| 端点 | 方法 | 调用方 |
|---|---|---|
| `stock-analysis/levels` | GET | components\stock-analysis\PriceAlertDialog.tsx, custom\stock-analysis\Page.tsx |
| `stock-analysis/reports` | POST | lib\stockAnalysisStore.ts |
| `stock-analysis/reports/{}` | DELETE/POST | lib\stockAnalysisStore.ts |

### 挖掘锁（Mining Lock）

| 端点 | 方法 | 调用方 |
|---|---|---|
| `backtest/mining/lock` | GET | pages\backtest\components\MiningLockControl.tsx |
| `backtest/mining/lock/recover` | POST | pages\backtest\components\MiningLockControl.tsx |
| `backtest/mining/lock/force-release` | POST | pages\backtest\components\MiningLockControl.tsx |

### 数据完整性巡检

| 端点 | 方法 | 调用方 |
|---|---|---|
| `data/integrity` | GET | components\data\DataIntegrityPanel.tsx, lib\useSharedQueries.ts |
| `data/integrity/scan` | POST | components\data\DataIntegrityPanel.tsx |
| `data/integrity/repair` | POST | components\data\DataIntegrityPanel.tsx |

### K 线

| 端点 | 方法 | 调用方 |
|---|---|---|
| `kline/minute-gaps` | GET | components\data\MinuteGapPanel.tsx |
| `kline/repair_minute_gaps` | POST | components\data\MinuteGapPanel.tsx |

### RPS 轮动

| 端点 | 方法 | 调用方 |
|---|---|---|
| `rps/rotation` | GET | components\RpsRotationDialog.tsx |
| `rps/rotation-analyze` | DELETE/POST | custom\review\Page.tsx |

### 任务注册表

| 端点 | 方法 | 调用方 |
|---|---|---|
| `task-registry/{}` | * | lib\taskRegistry.ts |
| `task-registry` | * | lib\taskRegistry.ts |

### 盘中流

| 端点 | 方法 | 调用方 |
|---|---|---|
| `intraday/subscriptions/{}` | DELETE/PUT | lib\useQuoteSubscription.ts |
| `intraday/data-versions` | GET | lib\useDataVersions.ts |

### 策略构建流

| 端点 | 方法 | 调用方 |
|---|---|---|
| `strategies/build` | POST | components\screener\StrategyBuilderDialog.tsx |
| `strategies/build/stream` | POST | components\screener\StrategyBuilderDialog.tsx |

### 个股 AI 分析

| 端点 | 方法 | 调用方 |
|---|---|---|
| `stock-analysis/analyze` | DELETE/POST | lib\stockAnalysisStore.ts |

### 其他

| 端点 | 方法 | 调用方 |
|---|---|---|
| `extension-packages` | POST | pages\settings\ImportCenter.tsx |

### 回测实验室（Lab）

| 端点 | 方法 | 调用方 |
|---|---|---|
| `backtest/lab/report` | GET | pages\backtest\StrategyGuardian.tsx |

### 复权因子管道

| 端点 | 方法 | 调用方 |
|---|---|---|
| `pipeline/adj-factor/run` | POST | components\data\AdjFactorSyncConfig.tsx |

### 扩展页面包（Ext Pages）

| 端点 | 方法 | 调用方 |
|---|---|---|
| `ext-pages/{}/bundle.js` | * | extensions\runtime.tsx |

### 数据 schema

| 端点 | 方法 | 调用方 |
|---|---|---|
| `data/schema/{}` | GET | components\data\SchemaModal.tsx |

### 数据源插件包

| 端点 | 方法 | 调用方 |
|---|---|---|
| `custom/source-packages/{}/manage` | POST | custom\source-packages\extension.tsx |

### 板块轮动

| 端点 | 方法 | 调用方 |
|---|---|---|
| `sector-rotation` | GET | components\SectorRotationCard.tsx |

### 模拟盘执行通道

| 端点 | 方法 | 调用方 |
|---|---|---|
| `custom/paper-execution/{}` | * | custom\paper\executionClient.ts |

### 策略 AI 迭代

| 端点 | 方法 | 调用方 |
|---|---|---|
| `strategies/ai/iterate` | POST | components\screener\StrategyBuilderDialog.tsx |

### 策略管理

| 端点 | 方法 | 调用方 |
|---|---|---|
| `strategies/{}/publish` | POST | components\screener\StrategyPoolDialog.tsx |

### 财报 AI 分析

| 端点 | 方法 | 调用方 |
|---|---|---|
| `financials/analyze` | DELETE/POST | lib\aiReportStore.ts |

## DORMANT（仅 api.ts 声明）

### 设置项写开关

- `settings/preferences/pipeline-index-symbols` — PUT
- `settings/preferences/realtime-quote-scope` — PUT
- `settings/preferences/system-notify` — PUT

### 策略管理

- `strategies/run` — POST
- `strategies/run-all` — POST

### K 线

- `kline/sync` — POST

### 扩展数据表（Ext Data）

- `ext-data/{}/values` — GET

### 数据负载

- `data/workload` — GET

### 模拟盘（Paper Trading）

- `paper/accounts` — GET

### 策略 AI 迭代

- `strategies/ai/test` — POST

### 策略守护（Guardian）

- `backtest/guardian/runs` — GET

### 自选导入

- `watchlist/ocr-status` — GET

## 复核命令

```bash
python scripts/dev/check-endpoint-coverage.py    # 全量对表（缺多少）
python scripts/dev/check-pull-endpoint-delta.py  # 只看本次 pull 新增（pull 配套义务）
python scripts/dev/unported-endpoints-report.py  # 重写本表（生死分级）
```
