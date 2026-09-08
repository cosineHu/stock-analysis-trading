"""票 M4-07 golden 生成器：真跑 vendored TSP 因子检验面产 Java 对拍期望。

数据来源（baseline e9359c4fa77e）:
  - app/backtest/factor.py   FactorBacktestService 静态管线（_attach_shared_next_return
                             → _calc_ic → _calc_yearly_ic → _calc_ic_decay →
                             _add_groups → _calc_group_nav → _calc_group_stats →
                             _calc_turnover → _calc_long_short）
  - app/backtest/stats_v2.py metrics_v2（NW HAC t / naive t / BH-FDR q /
                             normal p / Acklam ppf / EM / DSR-PSR）

调用序严格复刻 _evaluate_panel（factor.py L539-641），全部经上游 staticmethod
执行——生成器不重实现任何统计公式。

产物（backend/testfix/src/test/resources/factors/）:
  factor-backtest-golden.json  两套配置（monthly/equal、weekly/factor_weight）的
                               IC/年度/衰减/分层净值/分组统计/多空/换手逐值期望
  stats-v2-golden.json         metrics_v2 固定向量期望

用法: python scripts/testfix/generate_factor_backtest_golden.py <repo-root>
（需在 external/tick-stock-panel/backend 可导入 app.* 的环境运行，polars>=1.0）
"""

from __future__ import annotations

import json
import math
import sys
from datetime import date, timedelta
from pathlib import Path

REPO = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[2]
TSP_BACKEND = REPO / "external" / "tick-stock-panel" / "backend"
sys.path.insert(0, str(TSP_BACKEND))

import polars as pl  # noqa: E402

from app.backtest.factor import FactorBacktestService, FactorConfig  # noqa: E402
from app.backtest import stats_v2  # noqa: E402


def trading_days(first: date, count: int) -> list[date]:
    days = []
    day = first
    while len(days) < count:
        if day.weekday() < 5:
            days.append(day)
        day = day + timedelta(days=1)
    return days


def fixture_panel() -> pl.DataFrame:
    """检验面板：6 symbol × 120 交易日，含停牌缺口（行缺席）、null close、
    因子并列值与 NaN（预热段 + 稀疏缺失）。因子 = 5 日动量（确定性手写）。"""
    days = trading_days(date(2025, 1, 1), 120)
    halts = {days[i] for i in range(60, 65)}          # 停牌缺口：行缺席（轴 JOIN 缺价 → null 收益）
    specs = {
        "600001.SH": lambda i: 10.0 * (1.0 + 0.004 * i + (0.01 if i % 11 == 0 else 0.0)),
        "000002.SZ": lambda i: 20.0 * (1.0 - 0.002 * i + 0.03 * math.sin(i * 0.7)),
        "300003.SZ": lambda i: 15.0 + (i % 17) * 0.2 - 0.01 * i,
        "600004.SH": lambda i: 8.0 + 0.9 * math.sin(i * 0.35) + 0.006 * i,
        "688005.SH": lambda i: 50.0 * (1.0 + 0.008 * i) * (1.02 if i % 13 == 0 else 1.0),
        "000006.SZ": lambda i: 12.0 + (i % 9) * 0.35,   # 阶梯状 → 大量并列值
    }
    rows = []
    for symbol, price_at in specs.items():
        for i, day in enumerate(days):
            if symbol == "300003.SZ" and day in halts:
                continue                                  # 停牌：无行
            close = None if (symbol == "688005.SH" and i in (40, 77)) else round(price_at(i), 4)
            rows.append({
                "symbol": symbol,
                "date": day,
                "close": close,
                "open": None if close is None else round(close * 0.995, 4),
                "high": None if close is None else round(close * 1.01, 4),
                "low": None if close is None else round(close * 0.985, 4),
                "volume": 1_000_000.0 + i * 3_000.0 + hash(symbol) % 7_000,
                "amount": 8e7 + i * 1e5,
            })
    panel = pl.DataFrame(rows).sort(["symbol", "date"])

    # 因子列：5 日动量（确定性手写）+ 并列块 + NaN 形态（预热段天然 NaN）。
    # 位置按行序推进（阶梯价格有重复 close，不可按值反查）。
    closes: dict[str, list[float | None]] = {s: [] for s in specs}
    for row in panel.iter_rows(named=True):
        closes[row["symbol"]].append(row["close"])
    positions: dict[str, int] = {s: -1 for s in specs}
    factor_values: list[float | None] = []
    for row in panel.iter_rows(named=True):
        symbol = row["symbol"]
        positions[symbol] += 1
        pos = positions[symbol]
        history = closes[symbol]
        if pos < 5 or history[pos] is None or history[pos - 5] in (None, 0):
            factor_values.append(None)
            continue
        value = history[pos] / history[pos - 5] - 1.0
        if symbol == "000006.SZ":                        # 阶梯价格 → 动量并列
            value = round(value, 6)
        if symbol == "600004.SH" and 90 <= pos < 96:     # 稀疏 NaN 段
            factor_values.append(None)
            continue
        factor_values.append(value)
    return panel.with_columns(pl.Series("f_mom_5", factor_values))


def dump_case(panel: pl.DataFrame, config: FactorConfig, trading_dates: list[date]) -> dict:
    """复刻 _evaluate_panel 管线（全部经上游 staticmethod），逐层导出期望。"""
    prepared = FactorBacktestService._attach_shared_next_return(
        panel, config, trading_dates=trading_dates)
    factor_col = config.factor_name
    return_columns = ["_next_return", *[f"_forward_return_{h}d" for h in (1, 3, 5)]]
    price_panel = (
        prepared.select(["symbol", "date", "close", factor_col, *return_columns])
        .filter((pl.col("date") >= config.start) & (pl.col("date") <= config.end))
        .filter(pl.col("close").is_not_null() & (pl.col("close") > 0))
    )
    total_price_rows = price_panel.height
    factored = price_panel.filter(
        pl.col(factor_col).is_not_null() & pl.col(factor_col).is_finite()
    ).sort(["symbol", "date"])
    assert not factored.is_empty()
    coverage = factored.height / total_price_rows

    ic_df = FactorBacktestService._calc_ic(factored, factor_col)
    valid_ic_df = ic_df.filter(pl.col("ic").is_not_null() & pl.col("ic").is_finite())
    ic_mean = float(valid_ic_df["ic"].mean())
    ic_std = float(valid_ic_df["ic"].std(ddof=0))
    ir = ic_mean / ic_std if ic_std and ic_std > 1e-8 else None
    ic_win_rate = float((valid_ic_df["ic"] > 0).mean())

    grouped = FactorBacktestService._add_groups(factored, factor_col, config.n_groups)
    # factor.py L611-616 原序：group_nav 未舍入直接喂统计/多空，_round_nav 仅在装配
    group_nav = FactorBacktestService._calc_group_nav(grouped, config)
    group_stats = FactorBacktestService._calc_group_stats(
        group_nav, config.start, config.end, config.rebalance)
    turnover = FactorBacktestService._calc_turnover(grouped, config)
    ls_nav, ls_stats = FactorBacktestService._calc_long_short(group_nav, config)

    return {
        "config": {
            "factor_name": config.factor_name,
            "symbols": config.symbols,
            "start": str(config.start),
            "end": str(config.end),
            "n_groups": config.n_groups,
            "rebalance": config.rebalance,
            "weight": config.weight,
            "fees_pct": config.fees_pct,
            "commission_pct": config.commission_pct,
            "stamp_tax_pct": config.stamp_tax_pct,
            "slippage_bps": config.slippage_bps,
            "asset_type": config.asset_type,
        },
        "trading_dates": [str(d) for d in trading_dates],
        "coverage": round(coverage, 4),
        "n_symbols": factored["symbol"].n_unique(),
        "n_dates": factored["date"].n_unique(),
        "ic_series": [
            {"date": str(row["date"]), "ic": row["ic"]}
            for row in valid_ic_df.iter_rows(named=True)
        ],
        "stats": {
            "ic_mean": round(ic_mean, 4),
            "ic_std": round(ic_std, 4),
            "ir": None if ir is None else round(ir, 4),
            "ic_win_rate": round(ic_win_rate, 4),
        },
        "yearly_ic": FactorBacktestService._calc_yearly_ic(valid_ic_df),
        "ic_decay": FactorBacktestService._calc_ic_decay(factored, factor_col),
        "group_nav": FactorBacktestService._round_nav(group_nav),
        "group_stats": group_stats,
        "turnover": None if turnover is None else round(turnover, 4),
        "long_short_nav": ls_nav,
        "long_short_stats": ls_stats,
    }


def panel_doc(panel: pl.DataFrame) -> dict:
    columns = {}
    for name in panel.columns:
        if name in ("symbol", "date"):
            continue
        columns[name] = [
            None if v is None or (isinstance(v, float) and math.isnan(v)) else v
            for v in panel[name].to_list()
        ]
    return {
        "symbols": panel["symbol"].to_list(),
        "dates": [str(d) for d in panel["date"].to_list()],
        "columns": columns,
    }


def build_backtest_golden() -> dict:
    panel = fixture_panel()
    days = sorted(set(d for d in panel["date"].to_list()))
    start, end = days[25], days[-1]
    in_range = [d for d in days if start <= d <= end]

    main_config = FactorConfig(
        factor_name="f_mom_5", symbols=None, start=start, end=end,
        n_groups=3, rebalance="daily", weight="equal",
        fees_pct=0.0002, slippage_bps=5.0, asset_type="stock",
    )
    weighted_config = FactorConfig(
        factor_name="f_mom_5", symbols=None, start=start, end=end,
        n_groups=5, rebalance="weekly", weight="factor_weight",
        fees_pct=0.0002, slippage_bps=3.0, asset_type="stock",
        commission_pct=0.0003, stamp_tax_pct=0.001,
    )
    monthly_config = FactorConfig(
        factor_name="f_mom_5", symbols=None, start=start, end=end,
        n_groups=4, rebalance="monthly", weight="equal",
        fees_pct=0.0002, slippage_bps=5.0, asset_type="stock",
    )
    return {
        "baseline": "e9359c4fa77e",
        "panel": panel_doc(panel),
        "cases": [
            dump_case(panel, main_config, in_range),
            dump_case(panel, weighted_config, in_range),
            dump_case(panel, monthly_config, in_range),
        ],
    }


def build_stats_golden() -> dict:
    import numpy as np

    rng = np.random.default_rng(42)
    ic_series = np.cumsum(rng.normal(0, 0.01, 60)).tolist()      # 高自相关
    rng2 = np.random.default_rng(7)
    values, last = [], 0.0
    for shock in rng2.normal(0, 0.01, 500):
        last = 0.9 * last + shock
        values.append(last)                                       # AR(0.9) 强自相关

    cases = []
    for lag in (1, 3, 5):
        nw = stats_v2.newey_west_t(ic_series, lag)
        cases.append({
            "values": ic_series, "lag": lag,
            "t": nw[0], "mean": nw[1], "se": nw[2],
        })
    nw_ar = stats_v2.newey_west_t(values, 5)
    cases.append({"values": values, "lag": 5, "t": nw_ar[0], "mean": nw_ar[1], "se": nw_ar[2]})

    insufficient = [
        {"values": [0.1, 0.2], "lag": 1},
        {"values": [], "lag": 1},
        {"values": [1.0] * 20, "lag": 1},   # 零方差
    ]
    return {
        "baseline": "e9359c4fa77e",
        "newey_west": cases,
        "newey_west_insufficient": insufficient,
        "naive_t": {
            "ic_series": stats_v2.naive_t(ic_series),
            "ar_series": stats_v2.naive_t(values),
            "two_points": stats_v2.naive_t([0.1, 0.2]),
            "zero_var": stats_v2.naive_t([1.0] * 9),
        },
        "normal_two_sided_p": {
            "t_1_96": stats_v2.normal_two_sided_p(1.959964),
            "t_0": stats_v2.normal_two_sided_p(0.0),
            "t_neg_2_5": stats_v2.normal_two_sided_p(-2.5),
        },
        "normal_ppf": {
            "p_0.975": stats_v2._normal_ppf(0.975),
            "p_0.5": stats_v2._normal_ppf(0.5),
            "p_0.001": stats_v2._normal_ppf(0.001),
            "p_0.999": stats_v2._normal_ppf(0.999),
            "p_0.02425": stats_v2._normal_ppf(0.02425),
            "p_0.97575": stats_v2._normal_ppf(1 - 0.02425),
        },
        "expected_max_sharpe": {
            "n10_v04": stats_v2.expected_max_sharpe(10, 0.04),
            "n100_v04": stats_v2.expected_max_sharpe(100, 0.04),
            "n1_v04": stats_v2.expected_max_sharpe(1, 0.04),
            "n10_v0": stats_v2.expected_max_sharpe(10, 0.0),
        },
        "deflated_sharpe_psr": {
            "plain": stats_v2.deflated_sharpe_psr(0.1, 2500, 0.0, 3.0, 0.0),
            "kurtosis10": stats_v2.deflated_sharpe_psr(0.1, 2500, 0.0, 10.0, 0.0),
            "em008": stats_v2.deflated_sharpe_psr(0.1, 2500, 0.0, 3.0, 0.08),
            "skew_neg": stats_v2.deflated_sharpe_psr(-0.2, 500, -1.2, 5.0, 0.05),
            "defaults": stats_v2.deflated_sharpe_psr(0.05, 120, None, None, 0.0),
            "too_few": stats_v2.deflated_sharpe_psr(0.1, 3),
            "degenerate": stats_v2.deflated_sharpe_psr(10.0, 100, 2.0, 40.0, 0.0),
        },
        "bh_fdr": {
            "wiki": stats_v2.bh_fdr_qvalues([0.001, 0.008, 0.039, 0.041, 0.042]),
            "shuffled": stats_v2.bh_fdr_qvalues([0.042, 0.001, 0.039]),
            "none_pass": stats_v2.bh_fdr_qvalues([None, 0.05]),
            "all_none": stats_v2.bh_fdr_qvalues([None, None]),
            "batch_like": stats_v2.bh_fdr_qvalues(
                [0.003, None, 0.42, 0.012, 0.31, None, 0.0005]),
        },
    }


def write(path: Path, doc: dict) -> None:
    path.write_text(json.dumps(doc, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"wrote {path} ({path.stat().st_size} bytes)")


def main() -> None:
    out_dir = REPO / "backend" / "testfix" / "src" / "test" / "resources" / "factors"
    out_dir.mkdir(parents=True, exist_ok=True)
    backtest_doc = build_backtest_golden()
    write(out_dir / "factor-backtest-golden.json", backtest_doc)
    stats_doc = build_stats_golden()
    write(out_dir / "stats-v2-golden.json", stats_doc)
    for index, case in enumerate(backtest_doc["cases"]):
        print(f"case {index}: ic_dates={len(case['ic_series'])}, "
              f"nav_rows={len(case['group_nav'])}, ls_rows={len(case['long_short_nav'])}, "
              f"groups={len(case['group_stats'])}, turnover={case['turnover']}")


if __name__ == "__main__":
    main()
