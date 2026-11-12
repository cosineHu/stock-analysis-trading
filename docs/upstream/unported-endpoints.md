# 未移植端点登记（vendor 有调用 · 后端无端点）

> **生成物**：`python scripts/dev/unported-endpoints-report.py` 覆盖重写，勿手改。

## 读法

| 分级 | 含义 | 处置 |
|---|---|---|
| **LIVE** | 有页面/组件真的调用，用户点得到 | 点下去 404。真缺口，按族排期或补「如实拒绝」占位 |
| **DORMANT** | 只在 `lib/api.ts` 登记、无调用方 | 当前不影响用户；一旦有页面接入即变 LIVE（埋着的雷） |

合计 **26** 条：LIVE 24 / DORMANT 2。

**「缺」的判定按 (方法, 路径) 二元组**。同一路径不同方法算不同端点——`GET /api/settings/preferences/{name}` 存在过，不代表 `PUT /api/settings/preferences/quote-interval` 存在；只比路径会把整族写开关判成「已实现」。

**判定纪律**：本表只登记「前端会发请求而后端没挂」的面，不判「该不该有」。是否排期取决于该子系统是否在 `docs/INTEGRATION-PLAN.md` 路线图内——不在册的族属「上游能力本仓暂无对应子系统」，不是漏移植。

## 按族汇总

| 族 | LIVE | DORMANT | 合计 |
|---|---|---|---|
| 模拟盘（Paper Trading） | 15 | 1 | 16 |
| 策略守护（Guardian） | 8 | 1 | 9 |
| 模拟盘执行通道 | 1 | 0 | 1 |

## LIVE（有页面调用，点了就 404）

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

### 模拟盘执行通道

| 端点 | 方法 | 调用方 |
|---|---|---|
| `custom/paper-execution/{}` | * | custom\paper\executionClient.ts |

## DORMANT（仅 api.ts 声明）

### 模拟盘（Paper Trading）

- `paper/accounts` — GET

### 策略守护（Guardian）

- `backtest/guardian/runs` — GET

## 复核命令

```bash
python scripts/dev/check-endpoint-coverage.py    # 全量对表（缺多少）
python scripts/dev/check-pull-endpoint-delta.py  # 只看本次 pull 新增（pull 配套义务）
python scripts/dev/unported-endpoints-report.py  # 重写本表（生死分级）
```
