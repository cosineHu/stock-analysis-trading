# 验收覆盖对账（机器生成，勿手改）

> `scripts/dev/acceptance-coverage.py --emit` 产出（checkpoint 补记·二十二）。
> 零覆盖 ≠ 缺陷：UI 消费面由 vendor LIVE 守线与 tsc 探测兜着；本清单是
> 「下次翻真 / 补验收」的靶子清单。刷新：`python -I scripts/dev/acceptance-coverage.py --emit`

- 后端端点：**488**
- e2e 覆盖：136
- FlowTest 覆盖：368
- 双面覆盖：109
- **零验收覆盖：93**（下列）

## /api/ai（1）

- `POST /api/ai/ping`

## /api/analysis-menus（2）

- `DELETE /api/analysis-menus/*`
- `GET /api/analysis-menus/*`

## /api/backtest（6）

- `DELETE /api/backtest/position-policies/*`
- `GET /api/backtest/guardian/runs/*/events`
- `PATCH /api/backtest/mining/config`
- `POST /api/backtest/guardian/run`
- `POST /api/backtest/position-policies`
- `POST /api/backtest/position-policies/validate`

## /api/custom（2）

- `POST /api/custom/source-packages/inspect`
- `POST /api/custom/source-packages/install`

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

## /api/import-center（3）

- `POST /api/import-center/inspect`
- `POST /api/import-center/page`
- `POST /api/import-center/project`

## /api/kline（6）

- `GET /api/kline/minute-gaps`
- `POST /api/kline/clear_minute`
- `POST /api/kline/extend_history`
- `POST /api/kline/rebuild_enriched`
- `POST /api/kline/sync_minute`
- `POST /api/kline/sync_minute_single`

## /api/pages-admin（2）

- `DELETE /api/pages-admin/source-extensions/*`
- `GET /api/pages-admin/backups/*`

## /api/paper（2）

- `GET /api/paper/auto_rules`
- `POST /api/paper/rebuild`

## /api/research-artifacts（1）

- `GET /api/research-artifacts/*/export`

## /api/settings（29）

- `DELETE /api/settings/ai`
- `DELETE /api/settings/api-tokens/*`
- `DELETE /api/settings/data-sources/*`
- `DELETE /api/settings/datasources/*`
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
- `GET /api/settings/sound-packs`
- `GET /api/settings/sound-packs/*/file`
- `POST /api/settings/api-tokens`
- `POST /api/settings/data-sources`
- `POST /api/settings/data-sources/test`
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

## /api/stock-analysis（1）

- `POST /api/stock-analysis/analyze`

## /api/strategies（9）

- `GET /api/strategies/*/source`
- `POST /api/strategies/*/publish`
- `POST /api/strategies/ai/save`
- `POST /api/strategies/code/save`
- `POST /api/strategies/composite/save`
- `POST /api/strategies/config`
- `POST /api/strategies/reload`
- `POST /api/strategies/run`
- `POST /api/strategies/run-all`

## /api/task-registry（2）

- `DELETE /api/task-registry/*`
- `PUT /api/task-registry/*`
