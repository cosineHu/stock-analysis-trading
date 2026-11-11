# 未移植端点登记（vendor 有调用 · 后端无端点）

> **生成物**：`python scripts/dev/unported-endpoints-report.py` 覆盖重写，勿手改。
> 生成时间随每次运行变化，内容以仓库当前状态为准。

## 读法

| 分级 | 含义 | 处置 |
|---|---|---|
| **LIVE** | 有页面/组件真的调用 `api.<name>(...)`，用户点得到 | 点下去 404。真缺口，按族排期或补「如实拒绝」占位 |
| **DORMANT** | 只在 `lib/api.ts` 登记、无调用方 | 当前不影响用户；一旦有页面接入即变 LIVE（埋着的雷） |

合计 **64** 条：LIVE 59 / DORMANT 5。

**判定纪律**：本表只登记「前端会发请求而后端没挂」的面，不判「该不该有」。是否排期取决于该子系统是否在 `docs/INTEGRATION-PLAN.md` 路线图内——不在册的族属「上游能力本仓暂无对应子系统」，不是漏移植。

## 按族汇总

| 族 | LIVE | DORMANT | 合计 |
|---|---|---|---|
| 模拟盘（Paper Trading） | 11 | 1 | 12 |
| 扩展数据表（Ext Data） | 8 | 1 | 9 |
| 设置中心未移植项 | 7 | 0 | 7 |
| 自定义助手（Assistant） | 5 | 0 | 5 |
| 策略守护（Guardian） | 4 | 1 | 5 |
| 升级守卫（Upgrade Guard） | 4 | 0 | 4 |
| 挖掘锁（Mining Lock） | 3 | 0 | 3 |
| 数据完整性巡检 | 3 | 0 | 3 |
| 盘中流 | 2 | 0 | 2 |
| 策略 AI 迭代 | 1 | 1 | 2 |
| 回测实验室（Lab） | 1 | 0 | 1 |
| 数据 schema | 1 | 0 | 1 |
| 扩展页面包（Ext Pages） | 1 | 0 | 1 |
| 财报 AI 分析 | 1 | 0 | 1 |
| 财报同步 | 1 | 0 | 1 |
| K 线修复 | 1 | 0 | 1 |
| 复盘 AI 分析 | 1 | 0 | 1 |
| 复权因子管道 | 1 | 0 | 1 |
| RPS 轮动 | 1 | 0 | 1 |
| 个股 AI 分析 | 1 | 0 | 1 |
| 策略构建流 | 1 | 0 | 1 |
| 数据负载 | 0 | 1 | 1 |

## LIVE（有页面调用，点了就 404）

### 模拟盘（Paper Trading）

| 端点 | 调用方 |
|---|---|
| `paper/account` | custom\paper\Page.tsx |
| `paper/arena/batch_create` | custom\paper\Page.tsx |
| `paper/auto_rules` | custom\paper\Page.tsx |
| `paper/compare` | custom\paper\Page.tsx |
| `paper/nav` | custom\paper\Page.tsx |
| `paper/orders` | custom\paper\Page.tsx |
| `paper/overview` | custom\paper\Page.tsx |
| `paper/rounds` | custom\paper\Page.tsx |
| `paper/settings` | custom\paper\Page.tsx |
| `paper/stats` | custom\paper\Page.tsx |
| `paper/trades` | custom\paper\Page.tsx |

### 扩展数据表（Ext Data）

| 端点 | 调用方 |
|---|---|
| `ext-data/config/import` | components\ext-data\ExtConfigTransfer.tsx |
| `ext-data/config/inspect` | components\ext-data\ExtConfigTransfer.tsx |
| `ext-data/detect-fields` | components\ext-data\CreateExtDialog.tsx, components\ext-data\EditExtDialog.tsx |
| `ext-data/{}` | components\ext-data\EditExtDialog.tsx |
| `ext-data/{}/fix-symbol` | components\ext-data\ExtDataStatCard.tsx |
| `ext-data/{}/pull` | components\ext-data\CreateExtDialog.tsx, components\ext-data\ExtDataPullPanel.tsx |
| `ext-data/{}/pull/run` | components\ext-data\CreateExtDialog.tsx, components\ext-data\ExtDataPullPanel.tsx, custom\concept-analysis\Page.tsx 等 4 处 |
| `ext-data/{}/pull/test` | components\ext-data\ExtDataPullPanel.tsx |

### 设置中心未移植项

| 端点 | 调用方 |
|---|---|
| `settings/ai/sponsor-models` | lib\sponsor-discount.ts |
| `settings/ai/test` | pages\settings\AI.tsx |
| `settings/emotion-score/config` | components\dashboard\EmotionScoreConfigDialog.tsx |
| `settings/onboarding/complete` | pages\Onboarding.tsx |
| `settings/sound-packs` | pages\settings\System.tsx |
| `settings/switch_endpoint` | components\EndpointTestDialog.tsx |
| `settings/test_endpoint` | components\EndpointTestDialog.tsx |

### 自定义助手（Assistant）

| 端点 | 调用方 |
|---|---|
| `custom/assistant/actions/{}/decision` | custom\assistant\client.ts |
| `custom/assistant/chat` | custom\assistant\client.ts |
| `custom/assistant/sessions` | custom\assistant\store.ts |
| `custom/assistant/status` | custom\assistant\client.ts |
| `custom/assistant/suggests` | custom\assistant\client.ts |

### 策略守护（Guardian）

| 端点 | 调用方 |
|---|---|
| `backtest/guardian/combinations/create` | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/combinations/scan` | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/overview` | pages\backtest\StrategyGuardian.tsx |
| `backtest/guardian/run` | pages\backtest\StrategyGuardian.tsx |

### 升级守卫（Upgrade Guard）

| 端点 | 调用方 |
|---|---|
| `upgrade-guard/dismiss-report` | pages\settings\System.tsx |
| `upgrade-guard/restore` | pages\settings\System.tsx |
| `upgrade-guard/scan` | pages\settings\System.tsx |
| `upgrade-guard/status` | pages\settings\System.tsx |

### 挖掘锁（Mining Lock）

| 端点 | 调用方 |
|---|---|
| `backtest/mining/lock` | pages\backtest\components\MiningLockControl.tsx |
| `backtest/mining/lock/force-release` | pages\backtest\components\MiningLockControl.tsx |
| `backtest/mining/lock/recover` | pages\backtest\components\MiningLockControl.tsx |

### 数据完整性巡检

| 端点 | 调用方 |
|---|---|
| `data/integrity` | components\data\DataIntegrityPanel.tsx, lib\useSharedQueries.ts |
| `data/integrity/repair` | components\data\DataIntegrityPanel.tsx |
| `data/integrity/scan` | components\data\DataIntegrityPanel.tsx |

### 盘中流

| 端点 | 调用方 |
|---|---|
| `intraday/data-versions` | lib\useDataVersions.ts |
| `intraday/stream` | lib\useQuoteStream.ts |

### 回测实验室（Lab）

| 端点 | 调用方 |
|---|---|
| `backtest/lab/report` | pages\backtest\StrategyGuardian.tsx |

### 数据 schema

| 端点 | 调用方 |
|---|---|
| `data/schema/{}` | components\data\SchemaModal.tsx |

### 扩展页面包（Ext Pages）

| 端点 | 调用方 |
|---|---|
| `ext-pages/{}/bundle.js` | extensions\runtime.tsx |

### 财报 AI 分析

| 端点 | 调用方 |
|---|---|
| `financials/analyze` | lib\aiReportStore.ts |

### 财报同步

| 端点 | 调用方 |
|---|---|
| `financials/sync/{}` | lib\useFinancials.ts |

### K 线修复

| 端点 | 调用方 |
|---|---|
| `kline/repair_minute_gaps` | components\data\MinuteGapPanel.tsx |

### 复盘 AI 分析

| 端点 | 调用方 |
|---|---|
| `market-recap/analyze` | custom\review\Page.tsx |

### 复权因子管道

| 端点 | 调用方 |
|---|---|
| `pipeline/adj-factor/run` | components\data\AdjFactorSyncConfig.tsx |

### RPS 轮动

| 端点 | 调用方 |
|---|---|
| `rps/rotation-analyze` | custom\review\Page.tsx |

### 个股 AI 分析

| 端点 | 调用方 |
|---|---|
| `stock-analysis/analyze` | lib\stockAnalysisStore.ts |

### 策略 AI 迭代

| 端点 | 调用方 |
|---|---|
| `strategies/ai/iterate` | components\screener\StrategyBuilderDialog.tsx |

### 策略构建流

| 端点 | 调用方 |
|---|---|
| `strategies/build/stream` | components\screener\StrategyBuilderDialog.tsx |

## DORMANT（仅 api.ts 声明）

### 策略守护（Guardian）

- `backtest/guardian/config`

### 数据负载

- `data/workload`

### 扩展数据表（Ext Data）

- `ext-data/{}/ingest`

### 模拟盘（Paper Trading）

- `paper/accounts`

### 策略 AI 迭代

- `strategies/ai/test`

## 复核命令

```bash
python scripts/dev/check-endpoint-coverage.py    # 全量对表（缺多少）
python scripts/dev/check-pull-endpoint-delta.py  # 只看本次 pull 新增（pull 配套义务）
python scripts/dev/unported-endpoints-report.py  # 重写本表（生死分级）
```
