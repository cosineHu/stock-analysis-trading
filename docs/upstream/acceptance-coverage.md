# 验收覆盖对账（机器生成，勿手改）

> `scripts/dev/acceptance-coverage.py --emit` 产出（checkpoint 补记·二十二）。
> 零覆盖 ≠ 缺陷：UI 消费面由 vendor LIVE 守线与 tsc 探测兜着；本清单是
> 「下次翻真 / 补验收」的靶子清单。刷新：`python -I scripts/dev/acceptance-coverage.py --emit`

- 后端端点：**488**
- e2e 覆盖：138
- FlowTest 覆盖：441
- 双面覆盖：122
- **零验收覆盖：31**（下列）

## /api/backtest（3）

- `GET /api/backtest/guardian/runs/*/events`
- `PATCH /api/backtest/mining/config`
- `POST /api/backtest/guardian/run`

## /api/data（2）

- `GET /api/data/schema/*`
- `GET /api/data/workload`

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

## /api/kline（6）

- `GET /api/kline/minute-gaps`
- `POST /api/kline/clear_minute`
- `POST /api/kline/extend_history`
- `POST /api/kline/rebuild_enriched`
- `POST /api/kline/sync_minute`
- `POST /api/kline/sync_minute_single`

## /api/settings（2）

- `DELETE /api/settings/datasources/*`
- `GET /api/settings/preferences/limit-ladder-monitor/run`

## /api/strategies（6）

- `POST /api/strategies/*/publish`
- `POST /api/strategies/ai/save`
- `POST /api/strategies/code/save`
- `POST /api/strategies/composite/save`
- `POST /api/strategies/run`
- `POST /api/strategies/run-all`

## /api/task-registry（2）

- `DELETE /api/task-registry/*`
- `PUT /api/task-registry/*`
