# 验收覆盖对账（机器生成，勿手改）

> `scripts/dev/acceptance-coverage.py --emit` 产出（checkpoint 补记·二十二）。
> 零覆盖 ≠ 缺陷：UI 消费面由 vendor LIVE 守线与 tsc 探测兜着；本清单是
> 「下次翻真 / 补验收」的靶子清单。刷新：`python -I scripts/dev/acceptance-coverage.py --emit`

- 后端端点：**523**
- e2e 覆盖：138
- FlowTest 覆盖：504
- 双面覆盖：122
- **零验收覆盖：3**（下列）

## /api/backtest（1）

- `POST /api/backtest/guardian/run`

## /api/engine-jobs（1）

- `GET /api/engine-jobs/*/results/*.zip`

## /api/strategies（1）

- `POST /api/strategies/run-all`
