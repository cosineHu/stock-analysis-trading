#!/usr/bin/env python3
"""M4 票01 回测内核 golden fixture 生成（scripts/testfix/generate-fixtures.py --backtest-only 调用）。

产出（fixtures/backtest/，显式动作、CI 不跑 Python）：

    backtest/panel/part.parquet              合成长面板（10 标的 × 250 交易日）
    backtest/cases.parquet                   撮合案例（两条路径 × 多套费用/口径/风控）
    backtest/expected/<case>/trades.parquet  逐笔交易（TSP Python 引擎真跑产出）
    backtest/expected/<case>/equity_curve.parquet
    backtest/expected/<case>/drawdown_curve.parquet
    backtest/expected/<case>/per_symbol.parquet
    backtest/expected/<case>/stats.parquet   stats dict 扁平化单行表（键口径见 flatten）

场景覆盖（spec Testing Decisions / 工单验收）：
  正常趋势、涨停一字禁买（四价一致 + 锁标志，含「锁标志在但四价不一致→可买」对照）、
  跌停一字禁卖挂 pending_exit 次日续卖、停牌拒单（零量四价同价 + 缺行情行两种形态）、
  当日卖出后同日回买被拒、open_t+1 vs close_t 双口径、费用/滑点（fees_pct 回退与
  commission/stamp 拆分两套）、风控退出（止损/止盈/移动止损/移动止盈）、max_hold、
  槽位/敞口/现金三重闸与 score_weight。

引擎口径：vendored engine.py 两条 matrix-native 生产路径——
  build_market_matrix(panel, entries, exits, entry/exit_delay_bars, signal ids)
  → BacktestEngine(None).simulate_independent_market_matrix / simulate_market_matrix。
statistics_ms（计时）与 market_matrix_bytes（numpy 实现相关）为非确定值，剔除不导出。
"""

from __future__ import annotations

import math
import os
import sys
from datetime import date as Date, timedelta
from pathlib import Path

import pyarrow as pa
import pyarrow.parquet as pq

REPO = Path(__file__).resolve().parents[2]
VENDORED_BACKEND = REPO / "external" / "tick-stock-panel" / "backend"
OUT_DIR = REPO / "backend" / "testfix" / "src" / "test" / "resources" / "fixtures" / "backtest"

SYMBOLS = [f"SIM{i:02d}.SZ" for i in range(10)]
DAYS = 250
FIRST_DAY = Date(2025, 6, 2)  # 周一起的连续工作日（合成为主，非真实日历）

PANEL_SCHEMA = pa.schema([
    ("symbol", pa.string()),
    ("date", pa.string()),
    ("open", pa.float64()),
    ("high", pa.float64()),
    ("low", pa.float64()),
    ("close", pa.float64()),
    ("volume", pa.float64()),
    ("score", pa.float64()),
    ("name", pa.string()),
    ("signal_limit_up", pa.bool_()),
    ("signal_limit_down", pa.bool_()),
    ("signal_buy", pa.bool_()),
    ("signal_sell", pa.bool_()),
])

CASES_SCHEMA = pa.schema([
    ("case_id", pa.string()),
    ("path", pa.string()),
    ("matching", pa.string()),
    ("entry_fill", pa.string()),
    ("exit_fill", pa.string()),
    ("fees_pct", pa.float64()),
    ("commission_pct", pa.float64()),
    ("stamp_tax_pct", pa.float64()),
    ("slippage_bps", pa.float64()),
    ("stop_loss_pct", pa.float64()),
    ("take_profit_pct", pa.float64()),
    ("trailing_stop_pct", pa.float64()),
    ("ttp_activate_pct", pa.float64()),
    ("ttp_drawdown_pct", pa.float64()),
    ("max_hold_days", pa.int64()),
    ("max_positions", pa.int64()),
    ("max_exposure_pct", pa.float64()),
    ("score_min", pa.float64()),
    ("score_max", pa.float64()),
    ("initial_capital", pa.float64()),
    ("position_sizing", pa.string()),
    ("raw_candidates", pa.int64()),
])

TRADES_SCHEMA = pa.schema([
    ("seq", pa.int64()),
    ("symbol", pa.string()),
    ("name", pa.string()),
    ("entry_date", pa.string()),
    ("exit_date", pa.string()),
    ("entry_price", pa.float64()),
    ("exit_price", pa.float64()),
    ("pnl_pct", pa.float64()),
    ("duration", pa.int64()),
    ("exit_reason", pa.string()),
    ("shares", pa.float64()),
    ("lots", pa.float64()),
    ("position_pct", pa.float64()),
    ("entry_value", pa.float64()),
    ("exit_value", pa.float64()),
    ("pnl_amount", pa.float64()),
    ("entry_score", pa.float64()),
    ("entry_signal_date", pa.string()),
    ("exit_signal_date", pa.string()),
    ("blocked_exit_days", pa.int64()),
    ("entry_signal_id", pa.string()),
    ("exit_signal_id", pa.string()),
])

PER_SYMBOL_SCHEMA = pa.schema([
    ("symbol", pa.string()),
    ("n_trades", pa.int64()),
    ("total_return", pa.float64()),
    ("win_rate", pa.float64()),
    ("best", pa.float64()),
    ("worst", pa.float64()),
])

CURVE_SCHEMA = pa.schema([("date", pa.string()), ("value", pa.float64())])
DRAWDOWN_SCHEMA = pa.schema([("date", pa.string()), ("value", pa.float64())])
PORTFOLIO_CURVE_SCHEMA = pa.schema([
    ("date", pa.string()), ("value", pa.float64()), ("cash", pa.float64()),
    ("positions", pa.int64()), ("exposure", pa.float64()),
])
INDEPENDENT_CURVE_SCHEMA = pa.schema([
    ("date", pa.string()), ("value", pa.float64()), ("positions", pa.int64()),
])

EXECUTION_KEYS = {
    "portfolio": [
        "buy_invalid_price", "buy_suspended", "buy_limit_up", "buy_no_slot", "buy_cash",
        "buy_lot_size", "buy_same_day_reentry", "buy_exposure", "buy_score_filter",
        "sell_invalid_price", "sell_suspended", "sell_limit_down", "pending_exit",
    ],
    "independent": [
        "buy_invalid_price", "buy_suspended", "buy_limit_up", "buy_score_filter",
        "buy_no_next_bar", "sell_invalid_price", "sell_suspended", "sell_limit_down",
        "sell_no_future", "pending_exit",
    ],
}

# stats 扁平化键（按路径全键集，None → null 列；Java 侧按同一全键集产出 actual）
DOUBLE_KEYS = ["avg_daily_candidates", "avg_return", "median_return", "win_rate",
               "profit_factor", "best", "worst", "avg_duration", "total_return",
               "annual_return", "max_drawdown", "sharpe", "sortino", "calmar",
               "avg_pnl", "avg_win", "avg_loss", "median_pnl", "avg_holding_days",
               "final_equity", "initial_capital", "avg_exposure", "max_exposure",
               "mc_maxdd_p50", "mc_maxdd_p95"]
INT_KEYS = ["n_candidates", "n_trades", "n_days", "pending_exit_positions"]
STRING_KEYS = ["mode", "full_kind", "error"]


def trading_days(count: int) -> list[Date]:
    days: list[Date] = []
    cursor = FIRST_DAY
    while len(days) < count:
        if cursor.weekday() < 5:
            days.append(cursor)
        cursor += timedelta(days=1)
    return days


def build_panel() -> tuple[list[dict], int]:
    """合成 10 标的 × 250 日面板；返回 (行列表, 原始入场候选数)。"""
    days = trading_days(DAYS)
    rows: list[dict] = []
    prev_close: dict[str, float] = {}
    for day_id, day in enumerate(days):
        for i, symbol in enumerate(SYMBOLS):
            if symbol == "SIM09.SZ" and 120 <= day_id <= 124:
                continue  # 缺行情行（停牌缺口形态：延迟右移跨缺口）
            base = 10.0 + i * 3.0
            close = base * (1 + 0.25 * math.sin((day_id + i * 17) / 19.0)
                            + 0.0012 * day_id * ((i % 3) - 1))
            close = round(max(close, 1.0), 2)
            prev = prev_close.get(symbol, close)
            open_ = prev
            high = round(max(open_, close) * 1.008, 2)
            low = round(min(open_, close) * 0.992, 2)
            volume = 1_000_000.0 + 100_000.0 * ((day_id * (i + 2)) % 7)
            limit_up = limit_down = False
            entry = exit_ = False

            if symbol == "SIM02.SZ" and day_id == 40 and symbol in prev_close:
                # 涨停一字：四价一致 + 锁标志 + 当日入场信号（close_t 拒 / open_t+1 落次日）
                one_price = round(prev * 1.10, 2)
                open_ = high = low = close = one_price
                limit_up = True
                entry = True
            elif symbol == "SIM02.SZ" and day_id == 41 and symbol in prev_close:
                # 对照：锁标志在但四价不一致（±0.3%）→ 可买
                high = round(open_ * 1.003, 2)
                low = round(open_ * 0.997, 2)
                limit_up = True
                entry = True
            elif symbol == "SIM03.SZ" and day_id == 61 and symbol in prev_close:
                # 跌停一字 + 卖出信号 → pending_exit 挂单，次日续卖
                one_price = round(prev * 0.90, 2)
                open_ = high = low = close = one_price
                limit_down = True
                exit_ = True
            elif symbol == "SIM04.SZ" and day_id in (80, 81, 82):
                # 停牌：零量 + 四价同价 → tradable=false；81 日入场/出场信号均被拒
                open_ = high = low = close = prev
                volume = 0.0
                entry = day_id == 81
                exit_ = day_id == 81
            elif symbol == "SIM05.SZ" and day_id in (100, 101):
                # 当日卖出禁当日回买：101 日卖出信号 + 入场信号同日
                entry = day_id in (100, 101)
                exit_ = day_id == 101
            elif symbol == "SIM06.SZ" and day_id == 110 and symbol in prev_close:
                # 信号在 110：open_t+1 下右移到 111 的一字涨停日 → buy_limit_up
                entry = True
            elif symbol == "SIM06.SZ" and day_id == 111 and symbol in prev_close:
                # 涨停一字（无信号）：承接 110 日的延迟信号
                one_price = round(prev * 1.10, 2)
                open_ = high = low = close = one_price
                limit_up = True
            elif symbol == "SIM07.SZ" and day_id == 150 and symbol in prev_close:
                # 跌停锁标志在但四价不一致 → 卖出放行（四价一致规则的反向对照）
                low = round(open_ * 0.90, 2)
                close = round(open_ * 0.92, 2)
                high = open_
                limit_down = True
                exit_ = True
            elif symbol == "SIM08.SZ" and day_id in (140, 141) and symbol in prev_close:
                # 停牌禁买：零量 + 四价同价，140 日入场信号（close_t 即拒 / open_t+1 落 141 同拒）
                open_ = high = low = close = prev
                volume = 0.0
                entry = day_id == 140

            # 周期性基础信号（错峰；与场景行互斥——场景行已占用时跳过）
            if not entry and not exit_ and not limit_up and not limit_down:
                entry = day_id % 9 == (i % 9) and day_id >= 3
                exit_ = (not entry) and day_id % 15 == ((i + 4) % 15) and day_id >= 8

            score = round(50 + 40 * math.sin((day_id + i * 17) / 19.0), 2)
            rows.append({
                "symbol": symbol,
                "date": day.isoformat(),
                "open": open_,
                "high": high,
                "low": low,
                "close": close,
                "volume": volume,
                "score": score,
                "name": f"模拟{i:02d}",
                "signal_limit_up": limit_up,
                "signal_limit_down": limit_down,
                "signal_buy": entry,
                "signal_sell": exit_,
            })
            prev_close[symbol] = close
    raw_candidates = sum(1 for r in rows if r["signal_buy"])
    return rows, raw_candidates


CASES = [
    {
        "case_id": "p_close_t",
        "path": "portfolio",
        "matching": "close_t", "entry_fill": None, "exit_fill": None,
        "fees_pct": 0.0002, "commission_pct": None, "stamp_tax_pct": None,
        "slippage_bps": 5.0,
        "stop_loss_pct": None, "take_profit_pct": None, "trailing_stop_pct": None,
        "ttp_activate_pct": None, "ttp_drawdown_pct": None,
        "max_hold_days": None, "max_positions": 4, "max_exposure_pct": 0.95,
        "score_min": None, "score_max": None,
        "initial_capital": 1_000_000.0, "position_sizing": "equal",
    },
    {
        "case_id": "p_open_t1",
        "path": "portfolio",
        "matching": "open_t+1", "entry_fill": None, "exit_fill": None,
        "fees_pct": 0.0002, "commission_pct": 0.0003, "stamp_tax_pct": 0.001,
        "slippage_bps": 10.0,
        "stop_loss_pct": 0.06, "take_profit_pct": 0.20, "trailing_stop_pct": 0.10,
        "ttp_activate_pct": 0.10, "ttp_drawdown_pct": 0.05,
        "max_hold_days": 30, "max_positions": 3, "max_exposure_pct": 1.0,
        "score_min": 30.0, "score_max": None,
        "initial_capital": 500_000.0, "position_sizing": "score_weight",
    },
    {
        "case_id": "i_close_t",
        "path": "independent",
        "matching": "close_t", "entry_fill": None, "exit_fill": None,
        "fees_pct": 0.0002, "commission_pct": 0.00025, "stamp_tax_pct": 0.0005,
        "slippage_bps": 5.0,
        "stop_loss_pct": 0.08, "take_profit_pct": 0.15, "trailing_stop_pct": None,
        "ttp_activate_pct": None, "ttp_drawdown_pct": None,
        "max_hold_days": 20, "max_positions": 10, "max_exposure_pct": 1.0,
        "score_min": 25.0, "score_max": None,
        "initial_capital": 1_000_000.0, "position_sizing": "equal",
    },
    {
        "case_id": "i_open_t1",
        "path": "independent",
        "matching": "open_t+1", "entry_fill": None, "exit_fill": None,
        "fees_pct": 0.0002, "commission_pct": None, "stamp_tax_pct": None,
        "slippage_bps": 10.0,
        "stop_loss_pct": None, "take_profit_pct": None, "trailing_stop_pct": 0.12,
        "ttp_activate_pct": 0.15, "ttp_drawdown_pct": 0.06,
        "max_hold_days": None, "max_positions": 10, "max_exposure_pct": 1.0,
        "score_min": None, "score_max": 90.0,
        "initial_capital": 1_000_000.0, "position_sizing": "equal",
    },
]


def case_to_config(case: dict):
    from app.backtest.engine import MatcherConfig

    return MatcherConfig(
        matching=case["matching"],
        entry_fill=case["entry_fill"] or case["matching"],
        exit_fill=case["exit_fill"] or case["matching"],
        fees_pct=case["fees_pct"],
        commission_pct=case["commission_pct"],
        stamp_tax_pct=case["stamp_tax_pct"],
        slippage_bps=case["slippage_bps"],
        stop_loss_pct=case["stop_loss_pct"],
        take_profit_pct=case["take_profit_pct"],
        trailing_stop_pct=case["trailing_stop_pct"],
        trailing_take_profit_activate_pct=case["ttp_activate_pct"],
        trailing_take_profit_drawdown_pct=case["ttp_drawdown_pct"],
        max_hold_days=case["max_hold_days"],
        max_positions=int(case["max_positions"]),
        max_exposure_pct=case["max_exposure_pct"],
        score_min=case["score_min"],
        score_max=case["score_max"],
        initial_capital=case["initial_capital"],
        position_sizing=case["position_sizing"],
    )


def flatten_stats(stats: dict, path: str) -> dict:
    """stats dict → 单行扁平记录（按路径全键集，None 保留 null；剔除非确定字段）。"""
    stats = {k: v for k, v in stats.items() if k not in ("statistics_ms", "market_matrix_bytes")}
    row: dict = {}
    for key in STRING_KEYS:
        row[key] = stats.get(key)
    for key in INT_KEYS:
        value = stats.get(key)
        row[key] = None if value is None else int(value)
    for key in DOUBLE_KEYS:
        value = stats.get(key)
        row[key] = None if value is None else float(value)
    for key in EXECUTION_KEYS[path]:
        value = (stats.get("execution") or {}).get(key)
        row[f"execution__{key}"] = None if value is None else int(value)
    shape = stats.get("market_matrix_shape")
    row["market_matrix_shape__0"] = None if shape is None else int(shape[0])
    row["market_matrix_shape__1"] = None if shape is None else int(shape[1])
    distribution = stats.get("return_distribution")
    for bin_index in range(20):
        if path == "independent" and distribution:
            entry = distribution[bin_index]
            row[f"return_distribution__{bin_index}__range"] = entry["range"]
            row[f"return_distribution__{bin_index}__count"] = int(entry["count"])
            row[f"return_distribution__{bin_index}__ratio"] = float(entry["ratio"])
        else:
            row[f"return_distribution__{bin_index}__range"] = None
            row[f"return_distribution__{bin_index}__count"] = None
            row[f"return_distribution__{bin_index}__ratio"] = None
    return row


def stats_schema(path: str) -> pa.schema:
    fields: list[pa.Field] = []
    fields.extend(pa.field(k, pa.string()) for k in STRING_KEYS)
    fields.extend(pa.field(k, pa.int64()) for k in INT_KEYS)
    fields.extend(pa.field(k, pa.float64()) for k in DOUBLE_KEYS)
    fields.extend(pa.field(f"execution__{k}", pa.int64()) for k in EXECUTION_KEYS[path])
    fields.append(pa.field("market_matrix_shape__0", pa.int64()))
    fields.append(pa.field("market_matrix_shape__1", pa.int64()))
    fields.extend(pa.field(f"return_distribution__{i}__range", pa.string()) for i in range(20))
    fields.extend(pa.field(f"return_distribution__{i}__count", pa.int64()) for i in range(20))
    fields.extend(pa.field(f"return_distribution__{i}__ratio", pa.float64()) for i in range(20))
    return pa.schema(fields)


def write_expected(case: dict, result, raw_candidates: int) -> dict:
    case_dir = OUT_DIR / "expected" / case["case_id"]
    case_dir.mkdir(parents=True, exist_ok=True)
    path_kind = case["path"]

    trade_rows = []
    for seq, trade in enumerate(result.trades):
        trade_rows.append({
            "seq": seq,
            "symbol": trade.symbol,
            "name": trade.name,
            "entry_date": str(trade.entry_date)[:10],
            "exit_date": str(trade.exit_date)[:10],
            "entry_price": trade.entry_price,
            "exit_price": trade.exit_price,
            "pnl_pct": trade.pnl_pct,
            "duration": int(trade.duration),
            "exit_reason": trade.exit_reason,
            "shares": trade.shares,
            "lots": trade.lots,
            "position_pct": trade.position_pct,
            "entry_value": trade.entry_value,
            "exit_value": trade.exit_value,
            "pnl_amount": trade.pnl_amount,
            "entry_score": trade.entry_score,
            "entry_signal_date": None if trade.entry_signal_date is None else str(trade.entry_signal_date)[:10],
            "exit_signal_date": None if trade.exit_signal_date is None else str(trade.exit_signal_date)[:10],
            "blocked_exit_days": int(trade.blocked_exit_days),
            "entry_signal_id": trade.entry_signal_id,
            "exit_signal_id": trade.exit_signal_id,
        })
    pq.write_table(pa.Table.from_pylist(trade_rows, schema=TRADES_SCHEMA),
                   case_dir / "trades.parquet")

    curve_rows = [{
        "date": str(row["date"])[:10],
        "value": float(row["value"]),
        "cash": None if "cash" not in row else float(row["cash"]),
        "positions": int(row["positions"]),
        "exposure": None if "exposure" not in row else float(row["exposure"]),
    } for row in result.equity_curve]
    curve_schema = PORTFOLIO_CURVE_SCHEMA if path_kind == "portfolio" else INDEPENDENT_CURVE_SCHEMA
    curve_rows = [{k: row.get(k) for k in curve_schema.names} for row in curve_rows]
    pq.write_table(pa.Table.from_pylist(curve_rows, schema=curve_schema),
                   case_dir / "equity_curve.parquet")

    dd_rows = [{"date": str(row["date"])[:10], "value": float(row["value"])}
               for row in result.drawdown_curve]
    pq.write_table(pa.Table.from_pylist(dd_rows, schema=DRAWDOWN_SCHEMA),
                   case_dir / "drawdown_curve.parquet")

    per_symbol_rows = [{
        "symbol": row["symbol"],
        "n_trades": int(row["n_trades"]),
        "total_return": float(row["total_return"]),
        "win_rate": float(row["win_rate"]),
        "best": float(row["best"]),
        "worst": float(row["worst"]),
    } for row in result.per_symbol_stats]
    pq.write_table(pa.Table.from_pylist(per_symbol_rows, schema=PER_SYMBOL_SCHEMA),
                   case_dir / "per_symbol.parquet")

    stats_row = flatten_stats(dict(result.stats), path_kind)
    pq.write_table(pa.Table.from_pylist([stats_row], schema=stats_schema(path_kind)),
                   case_dir / "stats.parquet")

    return {
        "path": path_kind,
        "trades": len(trade_rows),
        "curve_points": len(curve_rows),
        "raw_candidates": int(raw_candidates),
        "execution": dict(result.stats.get("execution") or {}),
    }


def run() -> int:
    global OUT_DIR
    sys.path.insert(0, str(VENDORED_BACKEND))
    os.environ.setdefault("DATA_DIR", str(VENDORED_BACKEND.parent / "data"))
    import polars as pl

    from app.backtest.engine import BacktestEngine, SimulationOptions
    from app.backtest.matrix import build_market_matrix

    rows, raw_candidates = build_panel()
    panel = pl.from_arrow(pa.Table.from_pylist(rows, schema=PANEL_SCHEMA))
    print(f"回测面板：{len(SYMBOLS)} 标的 × {DAYS} 交易日 = {panel.height} 行，"
          f"原始入场候选 {raw_candidates}")

    # 生成到 staging：场景自检通过才整体替换正式产物——失败时旧产物与旧 manifest
    # 保持成对一致（避免「新 fixtures + 旧 manifest」中间态），staging 用后即清。
    final_dir = OUT_DIR
    staging = final_dir.with_name(final_dir.name + ".staging")
    if staging.exists():
        import shutil
        shutil.rmtree(staging)
    staging.mkdir(parents=True)
    (staging / "panel").mkdir()
    (staging / "expected").mkdir()
    OUT_DIR = staging
    pq.write_table(pa.Table.from_pylist(rows, schema=PANEL_SCHEMA),
                   OUT_DIR / "panel" / "part.parquet")
    case_rows = [{**case,
                  "entry_fill": case["entry_fill"] or case["matching"],
                  "exit_fill": case["exit_fill"] or case["matching"],
                  "max_hold_days": case["max_hold_days"],
                  "max_positions": int(case["max_positions"]),
                  "raw_candidates": int(raw_candidates)}
                 for case in CASES]
    pq.write_table(pa.Table.from_pylist(case_rows, schema=CASES_SCHEMA),
                   OUT_DIR / "cases.parquet")

    engine = BacktestEngine(None)
    summaries = {}
    for case in CASES:
        matrix = build_market_matrix(
            panel,
            panel["signal_buy"],
            panel["signal_sell"],
            entry_delay_bars=1 if case["matching"] == "open_t+1" else 0,
            exit_delay_bars=1 if case["matching"] == "open_t+1" else 0,
            entry_signal_ids=["signal_buy"],
            exit_signal_ids=["signal_sell"],
        )
        config = case_to_config(case)
        if case["path"] == "portfolio":
            result = engine.simulate_market_matrix(matrix, config, options=SimulationOptions())
        else:
            result = engine.simulate_independent_market_matrix(
                matrix, raw_candidates, config, options=SimulationOptions())
        summaries[case["case_id"]] = write_expected(case, result, raw_candidates)
        execution = summaries[case["case_id"]]["execution"]
        print(f"  {case['case_id']}: trades={summaries[case['case_id']]['trades']} "
              f"pending_exit={execution.get('pending_exit', 0)} "
              f"buy_limit_up={execution.get('buy_limit_up', 0)} "
              f"sell_limit_down={execution.get('sell_limit_down', 0)} "
              f"suspended={execution.get('buy_suspended', 0) + execution.get('sell_suspended', 0)} "
              f"same_day_reentry={execution.get('buy_same_day_reentry', 0)}")

    # 场景覆盖自检：每类边界场景至少在一个案例中真实发生，且每案例成交样本充足；
    # 否则中止（fixture 形态劣化在生成期暴露，而非等 golden 漂移才发现）。
    problems = []
    for case_id, summary in summaries.items():
        if summary["trades"] < 20:
            problems.append(f"{case_id}: 成交样本过少（{summary['trades']}）")
    portfolio_execs = [s["execution"] for s in summaries.values() if s["path"] == "portfolio"]
    independent_execs = [s["execution"] for s in summaries.values() if s["path"] == "independent"]

    def occurs(execs, key):
        return any((e or {}).get(key, 0) > 0 for e in execs)

    for family, execs, label in (("portfolio", portfolio_execs, "组合路径"),
                                 ("independent", independent_execs, "独立路径")):
        if not occurs(execs, "pending_exit"):
            problems.append(f"{label}: pending_exit 未发生（跌停一字/停牌续卖场景失效）")
    if not occurs(portfolio_execs + independent_execs, "buy_limit_up"):
        problems.append("buy_limit_up 未发生（涨停一字禁买场景失效）")
    if not occurs(portfolio_execs + independent_execs, "sell_limit_down"):
        problems.append("sell_limit_down 未发生（跌停一字禁卖场景失效）")
    if not occurs(portfolio_execs + independent_execs, "buy_suspended"):
        problems.append("buy_suspended 未发生（停牌拒买场景失效）")
    if not occurs(portfolio_execs + independent_execs, "sell_suspended"):
        problems.append("sell_suspended 未发生（停牌拒卖场景失效）")
    if not occurs(portfolio_execs, "buy_same_day_reentry"):
        problems.append("buy_same_day_reentry 未发生（当日卖出禁当日回买场景失效）")
    if problems:
        print("场景覆盖自检失败——中止（正式产物与 manifest 未动）：", file=sys.stderr)
        for problem in problems:
            print("  -", problem, file=sys.stderr)
        import shutil
        shutil.rmtree(staging)
        return 1
    print("场景覆盖自检通过：一字禁买/禁卖挂起/停牌拒单/同日回买拒绝 全部发生")

    # 自检通过：staging 整体替换正式产物，再登记 manifest（产物与登记始终成对）
    import shutil
    if final_dir.exists():
        shutil.rmtree(final_dir)
    staging.rename(final_dir)
    OUT_DIR = final_dir
    manifest_path = OUT_DIR.parent / "manifest.json"
    if manifest_path.exists():
        import json
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        manifest["expected_backtest"] = {
            "rows": {"panel": panel.height, "raw_candidates": raw_candidates},
            "cases": {cid: {"path": s["path"], "trades": s["trades"],
                            "curve_points": s["curve_points"]}
                      for cid, s in summaries.items()},
            "engine": ("vendored engine.py 两条 matrix-native 路径"
                       "（simulate_independent_market_matrix / simulate_market_matrix），"
                       "build_market_matrix 面板入口，statistics_ms/market_matrix_bytes 剔除"),
            "scenarios": ("涨停一字禁买（含锁标志在但四价不一致对照）/跌停一字禁卖挂 "
                          "pending_exit 次日续卖/停牌拒单（零量四价同价 + 缺行情行）/"
                          "当日卖出禁当日回买/open_t+1 vs close_t/费用滑点（fees_pct 回退与 "
                          "commission+stamp 拆分）/风控退出/max_hold/槽位敞口现金三重闸/"
                          "score_weight"),
            "generator": "scripts/testfix/generate_backtest_fixtures.py（--backtest-only）",
        }
        manifest_path.write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print("manifest.json 已登记 expected_backtest。")

    return 0


if __name__ == "__main__":
    raise SystemExit(run())
