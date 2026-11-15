# 验收覆盖对账（机器生成，勿手改）

> `scripts/dev/acceptance-coverage.py --emit` 产出（checkpoint 补记·二十二）。
> 零覆盖 ≠ 缺陷：UI 消费面由 vendor LIVE 守线与 tsc 探测兜着；本清单是
> 「下次翻真 / 补验收」的靶子清单。刷新：`python -I scripts/dev/acceptance-coverage.py --emit`

- 后端端点：**473**
- e2e 覆盖：106
- FlowTest 覆盖：295
- 双面覆盖：80
- **零验收覆盖：152**（下列）

## /api/ai（1）

- `POST /api/ai/ping`

## /api/analysis-menus（2）

- `DELETE /api/analysis-menus/*`
- `GET /api/analysis-menus/*`

## /api/backtest（7）

- `DELETE /api/backtest/position-policies/*`
- `GET /api/backtest/guardian/runs/*/events`
- `GET /api/backtest/mining/runs/*/events`
- `PATCH /api/backtest/mining/config`
- `POST /api/backtest/guardian/run`
- `POST /api/backtest/position-policies`
- `POST /api/backtest/position-policies/validate`

## /api/config-backup（3）

- `GET /api/config-backup/export`
- `POST /api/config-backup/apply`
- `POST /api/config-backup/inspect`

## /api/custom（3）

- `POST /api/custom/assistant/chat`
- `POST /api/custom/source-packages/inspect`
- `POST /api/custom/source-packages/install`

## /api/custom-signals（2）

- `DELETE /api/custom-signals/*`
- `GET /api/custom-signals/options`

## /api/data（3）

- `GET /api/data/schema/*`
- `GET /api/data/workload`
- `POST /api/data/valuations/refresh`

## /api/definitions（5）

- `POST /api/definitions/resources/apply`
- `POST /api/definitions/resources/export`
- `POST /api/definitions/resources/export/preview`
- `POST /api/definitions/resources/inspect`
- `POST /api/definitions/smoke`

## /api/etf（1）

- `GET /api/etf/board`

## /api/ext-data（10）

- `GET /api/ext-data/*/config/export`
- `GET /api/ext-data/*/dimension-intraday`
- `GET /api/ext-data/*/dimension-members`
- `GET /api/ext-data/*/series`
- `GET /api/ext-data/schema-all`
- `POST /api/ext-data/*/upload`
- `POST /api/ext-data/config/import`
- `POST /api/ext-data/config/inspect`
- `POST /api/ext-data/detect-fields`
- `POST /api/ext-data/detect-url`

## /api/ext-pages（6）

- `DELETE /api/ext-pages/*`
- `POST /api/ext-pages/import-source`
- `POST /api/ext-pages/import-source/from-project`
- `POST /api/ext-pages/upload`
- `PUT /api/ext-pages/*/enabled`
- `PUT /api/ext-pages/*/manifest`

## /api/extension-packages（3）

- `POST /api/extension-packages/*/manage`
- `POST /api/extension-packages/frontend`
- `POST /api/extension-packages/install`

## /api/factors（1）

- `POST /api/factors/custom/*/unarchive`

## /api/financials（7）

- `DELETE /api/financials/reports/*`
- `GET /api/financials/balance-sheet`
- `GET /api/financials/cash-flow`
- `GET /api/financials/metrics`
- `GET /api/financials/reports`
- `POST /api/financials/analyze`
- `POST /api/financials/reports`

## /api/fund（4）

- `GET /api/fund/holdings`
- `GET /api/fund/nav`
- `GET /api/fund/profile`
- `GET /api/fund/snapshot`

## /api/health（1）

- `GET /api/health`

## /api/import-center（3）

- `POST /api/import-center/inspect`
- `POST /api/import-center/page`
- `POST /api/import-center/project`

## /api/index（3）

- `GET /api/index/daily`
- `GET /api/index/minute`
- `POST /api/index/sync_daily`

## /api/kline（6）

- `GET /api/kline/minute-gaps`
- `POST /api/kline/clear_minute`
- `POST /api/kline/extend_history`
- `POST /api/kline/rebuild_enriched`
- `POST /api/kline/sync_minute`
- `POST /api/kline/sync_minute_single`

## /api/m（1）

- `GET /api/m`

## /api/market-recap（6）

- `DELETE /api/market-recap/reports/*`
- `GET /api/market-recap/auction-benchmark`
- `GET /api/market-recap/dragon-tiger`
- `GET /api/market-recap/reports`
- `POST /api/market-recap/analyze`
- `POST /api/market-recap/reports`

## /api/pages-admin（2）

- `DELETE /api/pages-admin/source-extensions/*`
- `GET /api/pages-admin/backups/*`

## /api/paper（3）

- `DELETE /api/paper/orders/*`
- `GET /api/paper/auto_rules`
- `POST /api/paper/rebuild`

## /api/pipeline（2）

- `GET /api/pipeline/jobs/*`
- `POST /api/pipeline/jobs/*/cancel`

## /api/rps（1）

- `POST /api/rps/rotation-analyze`

## /api/settings（36）

- `DELETE /api/settings/ai`
- `DELETE /api/settings/api-tokens/*`
- `DELETE /api/settings/data-sources/*`
- `DELETE /api/settings/datasources/*`
- `DELETE /api/settings/llm/*`
- `DELETE /api/settings/notify/channels/*`
- `DELETE /api/settings/plugin-key/*`
- `DELETE /api/settings/plugins/*/install`
- `DELETE /api/settings/sound-packs/*`
- `DELETE /api/settings/tickflow-key`
- `GET /api/settings/ai/sponsor-models`
- `GET /api/settings/data-sources/*`
- `GET /api/settings/emotion-score/config`
- `GET /api/settings/endpoints`
- `GET /api/settings/preferences/limit-ladder-monitor/run`
- `GET /api/settings/preferences/screener-result-columns`
- `GET /api/settings/push/subscriptions`
- `GET /api/settings/sound-packs`
- `GET /api/settings/sound-packs/*/file`
- `POST /api/settings/api-tokens`
- `POST /api/settings/data-sources`
- `POST /api/settings/data-sources/test`
- `POST /api/settings/datasources/*/donate`
- `POST /api/settings/datasources/*/probe`
- `POST /api/settings/llm/*/test`
- `POST /api/settings/notify/channels/*/test`
- `POST /api/settings/onboarding/complete`
- `POST /api/settings/plugin-key`
- `POST /api/settings/plugins/*/install`
- `POST /api/settings/sound-packs`
- `POST /api/settings/switch_endpoint`
- `POST /api/settings/test_endpoint`
- `POST /api/settings/tickflow-key`
- `PUT /api/settings/emotion-score/config`
- `PUT /api/settings/llm/*`
- `PUT /api/settings/notify/channels/*`

## /api/stock（1）

- `GET /api/stock/detail`

## /api/stock-analysis（4）

- `DELETE /api/stock-analysis/reports/*`
- `GET /api/stock-analysis/reports`
- `POST /api/stock-analysis/analyze`
- `POST /api/stock-analysis/reports`

## /api/strategies（12）

- `DELETE /api/strategies/config/*`
- `GET /api/strategies/*`
- `GET /api/strategies/*/source`
- `POST /api/strategies/*/publish`
- `POST /api/strategies/ai/save`
- `POST /api/strategies/build/stream`
- `POST /api/strategies/code/save`
- `POST /api/strategies/composite/save`
- `POST /api/strategies/config`
- `POST /api/strategies/reload`
- `POST /api/strategies/run`
- `POST /api/strategies/run-all`

## /api/strategy-pool（4）

- `POST /api/strategy-pool/entries/*`
- `POST /api/strategy-pool/strategies/*/archive`
- `POST /api/strategy-pool/strategies/*/group`
- `POST /api/strategy-pool/strategies/*/unarchive`

## /api/task-registry（2）

- `DELETE /api/task-registry/*`
- `PUT /api/task-registry/*`

## /api/track（1）

- `GET /api/track/registrations/*`

## /api/upgrade-guard（3）

- `POST /api/upgrade-guard/dismiss-report`
- `POST /api/upgrade-guard/restore`
- `POST /api/upgrade-guard/scan`

## /api/watchlist（3）

- `DELETE /api/watchlist/groups/*/members/*`
- `POST /api/watchlist/groups/*/clear`
- `POST /api/watchlist/groups/*/members/*`
