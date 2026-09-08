#!/usr/bin/env python3
"""testfix golden 对拍 fixture 生成（M2 票01/02/03 + M4 票04，spec §对拍体系 / INTEGRATION-PLAN §12.6）。

从真实 TSP 数据目录切片产出对拍 fixtures：

    fixtures/
      seed/kline_daily/date=YYYY-MM-DD/part.parquet   原始日K切片（8 列，未复权）
      seed/adj_factor/all.parquet                     种子标的全历史复权因子
      seed/instruments/instruments.parquet            种子标的名称/涨跌停价/股本切片
      expected/kline_daily_enriched/date=…/part.parquet  TSP compute_enriched 落盘 15 列切片
      expected/indicators/part.parquet                计算态指标列（票02 趋势/基础族 +
                                                       票03 振荡/波动族 + 票04 派生族
                                                       16 列，vendored
                                                       compute_enriched 真跑产出）
      manifest.json                                   种子构成/窗口/校验结果/文件清单

期望产物来源说明（决策记录）：
  - 15 列基础列：TSP kline_daily_enriched 分区本身就是 vendored TSP 流水线
    （external/tick-stock-panel/backend/app/indicators/pipeline.py）的真实落盘输出，
    以其锁定版本依赖计算——切片真实产物比本机临时环境重算更忠实。
  - 计算态指标列（ma5…/vol_*/change_pct 等，不落盘）：必须真跑 vendored
    compute_enriched（seed kline + adj_factor 输入）生成；并交叉复核其重算的
    15 列基础列与真实落盘切片逐值一致（键集/直通列/前复权），确保
    「重算语义 == 落盘语义」。冷启动口径：TSP 源数据 kline_daily 恰好始于
    种子窗口首日（2025-09-08），窗口头部 null（maN 窗口未满等）本身是 golden
    的一部分（票02 决策；窗口首行连板计数均为 0 佐证落盘同为冷启动计算）。

用法：
    python scripts/testfix/generate-fixtures.py [--tsp-data DIR]     # 全量再生成
    python scripts/testfix/generate-fixtures.py --indicators-only    # 只（重）算指标期望，
                                                                     # 不动票01 既有切片
    python scripts/testfix/generate-fixtures.py --backtest-only     # 只（重）算回测 golden 期望
                                                                     # （M4 票01，合成面板驱动 TSP 引擎）

依赖：pyarrow + polars + pydantic-settings（vendored pipeline 的依赖链；
生成步骤是显式动作，CI 不执行 Python，只跑已入库 fixture 的 Java 比对）。
上游 checkpoint 掐进或口径变更时重新生成并提交（见 backend/testfix/README.md）。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import shutil
import sys
from datetime import date as Date
from pathlib import Path

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.dataset as ds
import pyarrow.parquet as pq

REPO = Path(__file__).resolve().parents[2]
DEFAULT_TSP_DATA = Path(r"D:\MyCode\PycharmProjects\tick-stock-panel\data")
VENDORED_BACKEND = REPO / "external" / "tick-stock-panel" / "backend"
OUT_DIR = REPO / "backend" / "testfix" / "src" / "test" / "resources" / "fixtures"

# 窗口 = 最近 N 个交易日分区（实际可用 241 个，N 取 min(250, 可用数)）。
WINDOW_DAYS = 250

# 种子标的（~20 × ≤250 交易日；形态覆盖：主板/创业板/科创板/北交所、ST/*ST、
# 停牌缺口=窗口内缺失交易日、窗口内除权事件、连板形态）。
# 选种依据见 manifest.json 与 backend/testfix/README.md。
SEED_SYMBOLS: dict[str, str] = {
    "600519.SH": "主板蓝筹（贵州茅台）；窗口内 2 次除权——前复权对拍主力",
    "000001.SZ": "主板（平安银行）；窗口内 2 次除权",
    "600036.SH": "主板（招商银行）；窗口内 2 次除权",
    "601318.SH": "主板（中国平安）；窗口内 2 次除权",
    "000651.SZ": "主板（格力电器）；窗口内 2 次除权",
    "601899.SH": "主板（紫金矿业）；窗口内 3 次除权",
    "002415.SZ": "深主板（海康威视）；窗口内 3 次除权",
    "001331.SZ": "主板（胜通能源）；停牌缺口 29 个交易日 + 14 连板形态",
    "002931.SZ": "深主板（锋龙股份）；停牌缺口 17 个交易日 + 连板形态",
    "003018.SZ": "深主板（金富科技）；连板形态",
    "603618.SH": "主板（杭电股份）；16 天连板形态（非 ST）",
    "600735.SH": "主板 ST（ST新华锦）；ST 5% 历史口径 + 停牌缺口 42 交易日 + 连板",
    "000609.SZ": "主板 *ST（*ST中迪）；22 天连板（ST 历史口径窗口内）",
    "000078.SZ": "主板 ST（ST海王）；ST 5% 历史口径",
    "688121.SH": "科创板 *ST（*ST卓然）；20% 涨跌幅 + 停牌缺口 43 交易日",
    "688001.SH": "科创板（华兴源创）；20% 涨跌幅 + 窗口内除权",
    "300750.SZ": "创业板（宁德时代）；20% 涨跌幅 + 窗口内除权",
    "300059.SZ": "创业板（东方财富）；20% 涨跌幅 + 窗口内除权",
    "920992.BJ": "北交所（中科美菱）；30% 涨跌幅 + 窗口内除权",
    "920982.BJ": "北交所（锦波生物）；30% 涨跌幅 + 窗口内 2 次除权",
}

KLINE_COLS = ["symbol", "date", "open", "high", "low", "close", "volume", "amount"]
ENRICHED_COLS = ["symbol", "date", "open", "high", "low", "close", "volume", "amount",
                 "raw_close", "raw_high", "raw_low", "turnover_rate",
                 "consecutive_limit_ups", "consecutive_limit_downs", "quote_ts"]

# 计算态指标期望列（票02 趋势/基础族 + 票03 振荡/波动族 + 票04 派生族；
# pipeline.compute_indicators 产出、不落盘）。票03 注意：TSP 实际列名是
# rsi_6/rsi_14/rsi_24（无 rsi_12）；BOLL 只有 upper/lower（无 mid——mid 即 ma20）；
# 票04 派生族注意：high_60d/low_60d 是 close（非 high/low 价）的 60 日滚动极值
# （含当日）；momentum_Nd 分母 = close.shift(N)；annual_vol_20d = 日简单收益的
# rolling_std(20)（ddof=1，窗口含首行 null 即 null）× 252**0.5；emaN 种子 = 首个
# close（adjust=False，行 0 即非 null）；口径以 pipeline.py 为准。
INDICATOR_COLS = ["symbol", "date", "ma5", "ma10", "ma20", "ma30", "ma60",
                  "vol_ma5", "vol_ratio_5d", "change_pct",
                  "macd_dif", "macd_dea", "macd_hist",
                  "rsi_6", "rsi_14", "rsi_24",
                  "boll_upper", "boll_lower",
                  "kdj_k", "kdj_d", "kdj_j",
                  "atr_14",
                  "momentum_5d", "momentum_10d", "momentum_20d", "momentum_30d",
                  "momentum_60d",
                  "ema5", "ema10", "ema20", "ema30", "ema60",
                  "annual_vol_20d", "amplitude", "prev_close",
                  "vol_ma10", "high_60d", "low_60d"]
EXPECTED_INDICATORS_REL = "expected/indicators/part.parquet"

# ---- 票06：策略信号期望（vendored matrix_native 策略真跑产出）----
EXPECTED_SIGNALS_REL = "expected/strategies/part.parquet"

# 26 个 vendored builtin 策略（id = 模块名 = META["id"]）。
STRATEGY_IDS = [
    "active_limit_gene", "boll_breakout", "breakout_new_high_60d",
    "broken_board_recovery", "bullish_alignment", "consecutive_limit_ups",
    "factor_rank_research", "high_turnover_surge", "limit_up_momentum",
    "long_lower_shadow_reversal", "low_volatility_leader",
    "ma_convergence_breakout", "ma_golden_cross", "macd_below_zero_revival",
    "macd_golden", "n_day_low_reversal", "near_limit_up", "oversold_bounce",
    "oversold_reversal", "platform_consolidation_breakout",
    "pullback_ma20_bounce", "pullback_to_support", "rsi_midline_pullback",
    "strong_open", "trend_breakout", "volume_price_surge",
]

# factor_rank_research 的 scoring 由 params 直传（TSP 无默认）：固定受控组合。
FACTOR_RANK_PARAMS = {
    "entry_score": 70.0,
    "exit_score": 40.0,
    "top_rank": 20,
    "scoring": {"momentum_20d": 0.4, "vol_ratio_5d": 0.3, "change_pct": 0.3},
    "directions": {},
}

# 与 Java 侧 testfix 口径一致的复核阈值（相对容差，spec Testing Decisions）。
REL_TOL = 1e-9

ST_LIMIT_CHANGE = Date(2026, 7, 6)  # TSP price_limits.MAIN_BOARD_ST_LIMIT_CHANGE_DATE


def load_tables(tsp_data: Path):
    hive = ds.partitioning(pa.schema([pa.field("date", pa.date32())]), flavor="hive")
    kline = ds.dataset(tsp_data / "kline_daily", format="parquet", partitioning=hive).to_table()
    enriched = ds.dataset(tsp_data / "kline_daily_enriched", format="parquet",
                          partitioning=hive).to_table()
    inst = pq.read_table(tsp_data / "instruments" / "instruments.parquet")
    adj = pq.read_table(tsp_data / "adj_factor" / "all.parquet")
    return kline, enriched, inst, adj


def limit_price(previous: float, pct: float, up: bool) -> float:
    """整数分半进位涨跌停价（TSP price_limits.polars_limit_price 同口径）。"""
    sign = 1 if up else -1
    numerator = math.floor((1 + sign * pct) * 100 + 0.5)
    cents = math.floor(previous * 100 + 0.5)
    return ((cents * numerator + 50) // 100) / 100


def limit_pct(symbol: str, d: Date, is_st: bool) -> float:
    if symbol.endswith(".BJ"):
        return 0.30
    if symbol.startswith(("300", "301", "688", "689")):
        return 0.20
    if is_st and d < ST_LIMIT_CHANGE:
        return 0.05
    return 0.10


def verify_slices(kline, enriched, adj, inst) -> list[str]:
    """落盘前复核：真实产物必须能被「种子 + 因子 + 名称」重推导，否则中止生成。

    复核口径 = Java 侧 testfix 测试将实现的同一套语义（TSP pipeline
    _apply_adj_factor / compute_limit_signals / filter_halt_days 的读取侧镜像）：
      1. kline 与 enriched 的 (symbol,date) 键集一致；
      2. raw_close/raw_high/raw_low、volume/amount 精确直通；
      3. 前复权 OHLC = 原始 × 1/∏(date 之后事件因子)，相对误差 ≤ REL_TOL；
      4. 连板/连跌计数可重推导（除权日参考价切换、±0.005 触板容差、
         主板 ST 5% 历史口径、窗口头部继承中的连板段跳过——TSP 状态全历史推进）。
    """
    problems: list[str] = []
    names = {r["symbol"]: r["name"] for r in inst.to_pylist()}

    for sym in SEED_SYMBOLS:
        k_rows = sorted((r for r in kline.to_pylist() if r["symbol"] == sym),
                        key=lambda r: r["date"])
        e_rows = sorted((r for r in enriched.to_pylist() if r["symbol"] == sym),
                        key=lambda r: r["date"])
        f_rows = sorted((r for r in adj.to_pylist() if r["symbol"] == sym),
                        key=lambda r: r["trade_date"])
        name = names.get(sym) or ""
        is_st = "ST" in name.upper()

        if len(k_rows) != len(e_rows) or any(
                kr["date"] != er["date"] for kr, er in zip(k_rows, e_rows)):
            problems.append(f"{sym}: kline/enriched 键集不一致")
            continue
        if not k_rows:
            problems.append(f"{sym}: 窗口内无数据")
            continue

        def kfac(d: Date) -> float:
            divide = 1.0
            for f in f_rows:
                if f["trade_date"] > d:
                    divide *= f["ex_factor"]
            return 1.0 / divide

        max_rel = 0.0
        for kr, er in zip(k_rows, e_rows):
            k = kfac(kr["date"])
            for col in ("open", "high", "low", "close"):
                exp, got = kr[col] * k, er[col]
                if exp != got:
                    max_rel = max(max_rel, abs(got - exp) / max(abs(exp), abs(got), 1e-300))
            if (er["raw_close"], er["raw_high"], er["raw_low"]) != (
                    kr["close"], kr["high"], kr["low"]):
                problems.append(f"{sym} {kr['date']}: raw_* 非精确直通")
            if (er["volume"], er["amount"]) != (kr["volume"], kr["amount"]):
                problems.append(f"{sym} {kr['date']}: volume/amount 非精确直通")
        if max_rel > REL_TOL:
            problems.append(f"{sym}: 前复权重推导相对误差 {max_rel:.2e} > {REL_TOL}")

        # 连板/连跌重推导
        first_zero = next((i for i, r in enumerate(e_rows)
                           if r["consecutive_limit_ups"] == 0), None)
        cnt_up = cnt_down = 0
        for i, (kr, er) in enumerate(zip(k_rows, e_rows)):
            if i == 0:
                sig_up = sig_down = False
            else:
                prev = k_rows[i - 1]
                k_today, k_yest = kfac(kr["date"]), kfac(prev["date"])
                # 除权日（复权比变化 >1e-6）以「前复权昨收」为交易所参考价，否则原始昨收
                prev_ref = (prev["close"] * k_yest
                            if abs(k_today - k_yest) > 1e-6 else prev["close"])
                if prev_ref > 0 and kr["close"] > 0:
                    pct = limit_pct(sym, kr["date"], is_st)
                    sig_up = kr["close"] >= limit_price(prev_ref, pct, True) - 0.005
                    sig_down = kr["close"] <= limit_price(prev_ref, pct, False) + 0.005
                else:
                    sig_up = sig_down = False
            cnt_up = cnt_up + 1 if sig_up else 0
            cnt_down = cnt_down + 1 if sig_down else 0
            # 窗口头部可能继承窗口前的连板段（TSP 状态自全历史推进），首个 0 值起才可比
            if first_zero is not None and i >= first_zero:
                if er["consecutive_limit_ups"] != cnt_up:
                    problems.append(
                        f"{sym} {kr['date']}: 连板推导 {cnt_up} != 期望 {er['consecutive_limit_ups']}")
                if er["consecutive_limit_downs"] != cnt_down:
                    problems.append(
                        f"{sym} {kr['date']}: 连跌推导 {cnt_down} != 期望 {er['consecutive_limit_downs']}")
    return problems


def generate_indicator_expectations(kline: pa.Table, adj: pa.Table,
                                    enriched: pa.Table) -> tuple[pa.Table, list[str], dict]:
    """真跑 vendored compute_enriched 产出计算态指标期望（票02 趋势/基础族 +
    票03 振荡/波动族 + 票04 派生族 16 列）。

    - 输入 = seed kline 切片（未复权 8 列）+ seed adj_factor（与 Java 侧完全同一份）；
    - instruments 不传：涨跌停信号/换手率不在本族期望列内；
    - 冷启动口径：源数据无窗口前历史，窗口头部 null（窗口未满）本身是 golden 一部分；
    - 交叉复核：重算出的 11 列基础列子集（前复权 OHLC + 直通列中可复算面；
      turnover_rate/连板计数/quote_ts 依赖 instruments 未纳入）必须与真实落盘切片
      逐值一致，证明「重算语义 == 落盘语义」——期望指标列由此同一语义产出。

    返回 (arrow 期望表, 问题列表, 元数据)。
    """
    sys.path.insert(0, str(VENDORED_BACKEND))
    # vendored app.config（pydantic-settings）需要 DATA_DIR 环境变量；指向 vendored
    # 工程的 data 目录（指标期望生成不读其数据，仅满足导入链）。
    os.environ.setdefault("DATA_DIR", str(VENDORED_BACKEND.parent / "data"))
    import polars as pl
    from app.indicators.pipeline import compute_enriched

    raw = pl.from_arrow(kline.select(KLINE_COLS))
    factors = pl.from_arrow(adj.select(["symbol", "trade_date", "ex_factor"]))
    out = compute_enriched(raw, factors=factors).sort(["symbol", "date"])

    problems = cross_check_recompute_vs_stored(out, enriched)

    expected = out.select(INDICATOR_COLS).sort(["symbol", "date"])
    meta = {
        "rows": expected.height,
        "columns": INDICATOR_COLS[2:],
        "engine": f"vendored compute_enriched (polars {pl.__version__}), cold-start",
    }
    return expected.to_arrow(), problems, meta


def cross_check_recompute_vs_stored(recomputed: "pl.DataFrame", enriched: pa.Table) -> list[str]:
    """重算的基础列 vs 真实落盘切片逐值复核（键集 / 直通列 / 前复权 OHLC）。"""
    problems: list[str] = []
    rec = recomputed.select(
        ["symbol", "date", "open", "high", "low", "close", "volume", "amount",
         "raw_close", "raw_high", "raw_low"]).to_dicts()
    stored = {}
    for r in enriched.select(["symbol", "date", "open", "high", "low", "close",
                              "volume", "amount", "raw_close", "raw_high",
                              "raw_low"]).to_pylist():
        stored[(r["symbol"], r["date"])] = r
    if len(rec) != len(stored):
        problems.append(f"行数不一致: 重算 {len(rec)} vs 落盘 {len(stored)}")
    max_rel = 0.0
    for r in rec:
        s = stored.get((r["symbol"], r["date"]))
        if s is None:
            problems.append(f"落盘缺失键 {r['symbol']} {r['date']}")
            continue
        for col in ("open", "high", "low", "close"):
            ev, got = r[col], s[col]
            if ev != got:
                max_rel = max(max_rel, abs(got - ev) / max(abs(ev), abs(got), 1e-300))
        for col in ("volume", "amount", "raw_close", "raw_high", "raw_low"):
            if r[col] != s[col]:
                problems.append(f"{r['symbol']} {r['date']}: {col} 重算 {r[col]} != 落盘 {s[col]}")
    if max_rel > REL_TOL:
        problems.append(f"前复权 OHLC 重算相对误差 {max_rel:.2e} > {REL_TOL}")
    return problems


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()[:16]


def generate_signal_expectations() -> tuple[pa.Table, list[str], dict]:
    """真跑 vendored matrix_native 策略产出信号期望（票06，entry/exit 双通道）。

    口径 = TSP 引擎运行时镜像（app/strategy/engine.py `_matrix_field_columns` +
    `_run_matrix_strategy`）：
      - 面板 = 已入库 fixtures 的 enriched 15 列 + expected/indicators 22 列 +
        instruments name + signal_limit_up/down（连板计数 >0 逐行等价派生，
        TSP matrix 的 limit_up_locked ⟵ panel signal_limit_up 同口径）；
      - field_columns = required_fields ∪ scoring_dependencies(META.scoring) ∪
        order_by——面板缺失的列（momentum_* 等虚拟因子）由 matrix_feature 从
        close/volume 即时计算，与引擎缺列静默跳过的行为一致；
      - 评估 = 每策略对其自有 MarketDataMatrix 整段历史逐格 compute_signals，
        落盘全部 (symbol, date) 的 entry/exit 命中（Java 侧以「截至该日的前缀
        窗口」逐日评估，二者逐标布尔比对）。

    返回 (arrow 信号表, 问题列表, 元数据)。
    """
    import importlib

    import polars as pl

    sys.path.insert(0, str(VENDORED_BACKEND))
    os.environ.setdefault("DATA_DIR", str(VENDORED_BACKEND.parent / "data"))
    from app.backtest.matrix import build_market_data_matrix
    from app.strategy.scoring import scoring_dependencies

    kline, enriched, adj = load_fixture_tables()
    indicators = pq.read_table(OUT_DIR / "expected" / "indicators" / "part.parquet")
    instruments = pq.read_table(OUT_DIR / "seed" / "instruments" / "instruments.parquet")

    # 面板装配（票06 golden 输入 = 票01/02/03 已入库期望，即 TSP 真实产物）
    panel = (
        pl.from_arrow(enriched.select([c for c in ENRICHED_COLS if c != "quote_ts"]))
        .join(pl.from_arrow(indicators), on=["symbol", "date"])
        .join(
            pl.from_arrow(instruments.select(["symbol", "name"])).select(
                ["symbol", "name"]),
            on="symbol",
            how="left",
        )
        .with_columns([
            (pl.col("consecutive_limit_ups") > 0).alias("signal_limit_up"),
            (pl.col("consecutive_limit_downs") > 0).alias("signal_limit_down"),
        ])
        .sort(["symbol", "date"])
    )
    present_pairs = panel.height
    problems: list[str] = []
    records: list[dict] = []
    stats: dict[str, dict] = {}

    for sid in STRATEGY_IDS:
        mod = importlib.import_module(f"app.strategy.builtin.{sid}")
        matrix_strategy = mod.MATRIX_STRATEGY
        meta_scoring = dict(getattr(mod, "META", {}).get("scoring") or {})
        params: dict = {}
        if sid == "factor_rank_research":
            params = FACTOR_RANK_PARAMS
            meta_scoring = {
                str(name): 1.0 for name in FACTOR_RANK_PARAMS["scoring"]
            }
        field_columns = set(matrix_strategy.required_fields())
        field_columns |= scoring_dependencies(meta_scoring)
        order_by = getattr(mod, "META", {}).get("order_by")
        if order_by and order_by != "score":
            field_columns.add(str(order_by))

        market = build_market_data_matrix(panel, field_columns=field_columns)
        signals = matrix_strategy.compute_signals(market, params)

        dates = [label[:10] for label in market.timestamp_labels]
        symbols = [str(value) for value in market.symbols]
        if (len(dates) * len(symbols)) == 0:
            problems.append(f"{sid}: 空矩阵")
            continue
        entry_hits = 0
        exit_hits = 0
        for time_id, date_label in enumerate(dates):
            for asset_id, symbol in enumerate(symbols):
                entry = int(signals.entry[time_id, asset_id]) != 0
                exit_ = int(signals.exit[time_id, asset_id]) != 0
                if entry:
                    records.append({"strategy_id": sid, "channel": "entry",
                                    "symbol": symbol, "date": date_label})
                    entry_hits += 1
                if exit_:
                    records.append({"strategy_id": sid, "channel": "exit",
                                    "symbol": symbol, "date": date_label})
                    exit_hits += 1
        stats[sid] = {
            "entry_hits": entry_hits,
            "exit_hits": exit_hits,
            "grid_cells": len(dates) * len(symbols),
            "warmup_bars": int(matrix_strategy.required_warmup_bars(params)),
            "field_columns": sorted(
                name for name in field_columns
                if name in {"consecutive_limit_ups", "raw_close", "turnover_rate",
                            "amount", "price_limit_pct", "rsi_14", "change_pct",
                            "vol_ratio_5d"}
            ),
        }
        print(f"  {sid}: entry={entry_hits} exit={exit_hits}")

    if not records:
        problems.append("26 个策略零命中——评估管线异常")
    table = pa.Table.from_pylist(records, schema=pa.schema([
        ("strategy_id", pa.string()),
        ("channel", pa.string()),
        ("symbol", pa.string()),
        ("date", pa.string()),
    ])).sort_by([("strategy_id", "ascending"), ("channel", "ascending"),
                 ("symbol", "ascending"), ("date", "ascending")])
    meta = {
        "rows": table.num_rows,
        "strategies": len(STRATEGY_IDS),
        "panel_rows": present_pairs,
        "engine": ("vendored matrix_native compute_signals（build_market_data_matrix + "
                   "engine._matrix_field_columns 口径），entry/exit 双通道，默认参数"),
        "per_strategy": stats,
        "factor_rank_params": FACTOR_RANK_PARAMS,
    }
    return table, problems, meta


def write_expected_indicators(expected: pa.Table) -> dict:
    """落盘 expected/indicators/part.parquet，返回文件清单条目。"""
    path = OUT_DIR / EXPECTED_INDICATORS_REL
    path.parent.mkdir(parents=True, exist_ok=True)
    pq.write_table(expected, path)
    return {"rows": expected.num_rows, "bytes": path.stat().st_size,
            "sha256_16": sha256(path)}


def load_fixture_tables() -> tuple[pa.Table, pa.Table, pa.Table]:
    """从已入库 fixtures 读取 seed kline / 真实落盘 enriched / 因子（--indicators-only 用）。"""
    hive = ds.partitioning(pa.schema([pa.field("date", pa.date32())]), flavor="hive")
    kline = ds.dataset(OUT_DIR / "seed" / "kline_daily", format="parquet",
                       partitioning=hive).to_table().select(KLINE_COLS)
    enriched = ds.dataset(OUT_DIR / "expected" / "kline_daily_enriched", format="parquet",
                          partitioning=hive).to_table().select(ENRICHED_COLS)
    adj = pq.read_table(OUT_DIR / "seed" / "adj_factor" / "all.parquet")
    return kline, enriched, adj


def regenerate_indicators_only() -> int:
    """--indicators-only：只（重）算指标期望，输入=已入库 fixtures，不动票01 切片。"""
    manifest_path = OUT_DIR / "manifest.json"
    if not manifest_path.exists():
        print("manifest.json 不存在——先跑全量生成", file=sys.stderr)
        return 1
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))

    kline, enriched, adj = load_fixture_tables()
    print(f"输入（已入库 fixtures）：kline {kline.num_rows} 行 / enriched {enriched.num_rows} 行"
          f" / 因子 {adj.num_rows} 行")
    print("真跑 vendored compute_enriched 生成指标期望（趋势/基础 + 振荡/波动 + 派生族 38 列）…")
    expected, problems, meta = generate_indicator_expectations(kline, adj, enriched)
    if problems:
        print("重算 vs 落盘复核失败——中止：", file=sys.stderr)
        for p in problems[:20]:
            print("  -", p, file=sys.stderr)
        return 1
    print("复核通过：重算基础列与真实落盘切片逐值一致（键集/直通列/前复权）")

    entry = write_expected_indicators(expected)
    manifest.setdefault("files", {})[EXPECTED_INDICATORS_REL] = entry
    manifest["expected_indicators"] = {**meta,
                                       "cross_check_vs_stored": "passed",
                                       "source": ("vendored compute_enriched(seed kline + "
                                                  "adj_factor) 真跑产出，见脚本 docstring 决策记录")}
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"写入 {EXPECTED_INDICATORS_REL}（{entry['rows']} 行）。"
          "请 git add 整个 fixtures/ 目录并提交（显式动作）。")
    return 0


def regenerate_signals_only() -> int:
    """--signals-only：只（重）算策略信号期望，输入=已入库 fixtures（需 polars 环境）。"""
    manifest_path = OUT_DIR / "manifest.json"
    if not manifest_path.exists():
        print("manifest.json 不存在——先跑全量生成", file=sys.stderr)
        return 1
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))

    print(f"输入（已入库 fixtures）：{OUT_DIR}")
    print("真跑 vendored matrix_native 策略生成信号期望（26 策略 × 全窗）…")
    signals, problems, meta = generate_signal_expectations()
    if problems:
        print("信号期望生成失败——中止：", file=sys.stderr)
        for p in problems[:20]:
            print("  -", p, file=sys.stderr)
        return 1

    path = OUT_DIR / EXPECTED_SIGNALS_REL
    path.parent.mkdir(parents=True, exist_ok=True)
    pq.write_table(signals, path)
    manifest.setdefault("files", {})[EXPECTED_SIGNALS_REL] = {
        "rows": signals.num_rows, "bytes": path.stat().st_size,
        "sha256_16": sha256(path),
    }
    manifest["expected_signals"] = meta
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"写入 {EXPECTED_SIGNALS_REL}（{signals.num_rows} 条命中）。"
          "请 git add 整个 fixtures/ 目录并提交（显式动作）。")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--tsp-data", type=Path, default=DEFAULT_TSP_DATA,
                    help="真实 TSP 数据目录（含 kline_daily/ kline_daily_enriched/ 等）")
    ap.add_argument("--indicators-only", action="store_true",
                    help="只（重）算 expected/indicators 指标期望：输入读已入库 fixtures，"
                         "不动票01 既有切片（需 polars 环境）")
    ap.add_argument("--signals-only", action="store_true",
                    help="只（重）算 expected/strategies 策略信号期望：输入读已入库 fixtures，"
                         "不动既有切片/指标期望（需 polars 环境，票06）")
    ap.add_argument("--backtest-only", action="store_true",
                    help="只（重）算 backtest/ 回测 golden 期望：合成面板 + 驱动 vendored TSP "
                         "回测引擎两条 matrix-native 路径产 expected（需 polars/numpy/pyarrow/duckdb 环境，M4 票01）")
    args = ap.parse_args()

    if args.backtest_only:
        from generate_backtest_fixtures import run as run_backtest
        return run_backtest()
    if args.signals_only:
        return regenerate_signals_only()
    if args.indicators_only:
        return regenerate_indicators_only()

    print(f"读取 TSP 数据: {args.tsp_data}")
    kline_all, enriched_all, inst_all, adj_all = load_tables(args.tsp_data)

    syms = pa.array(list(SEED_SYMBOLS))
    all_dates = sorted(set(kline_all["date"].to_pylist()))
    window = all_dates[-min(WINDOW_DAYS, len(all_dates)):]
    win_lo, win_hi = pa.scalar(window[0]), pa.scalar(window[-1])
    in_win = (pc.field("date") >= win_lo) & (pc.field("date") <= win_hi)
    seed_sym = pc.is_in(pc.field("symbol"), value_set=syms)

    kline = kline_all.filter(in_win & seed_sym).select(KLINE_COLS)
    enriched = enriched_all.filter(in_win & seed_sym).select(ENRICHED_COLS)
    adj = adj_all.filter(pc.is_in(pc.field("symbol"), value_set=syms))
    inst = inst_all.filter(pc.is_in(pc.field("symbol"), value_set=syms))
    print(f"窗口: {window[0]} ~ {window[-1]}（{len(window)} 交易日），种子 {len(SEED_SYMBOLS)} 标的，"
          f"kline {kline.num_rows} 行 / enriched {enriched.num_rows} 行 / 因子 {adj.num_rows} 行")

    print("复核切片（种子+因子+名称 可重推导真实产物）…")
    problems = verify_slices(kline, enriched, adj, inst)
    if problems:
        print("复核失败——中止（上游口径可能已变，先排查再生成）：", file=sys.stderr)
        for p in problems[:20]:
            print("  -", p, file=sys.stderr)
        return 1
    print("复核通过：键集/直通列/前复权/连板计数 全部一致")

    print("真跑 vendored compute_enriched 生成指标期望（趋势/基础 + 振荡/波动 + 派生族 38 列）…")
    expected_ind, ind_problems, ind_meta = generate_indicator_expectations(kline, adj, enriched)
    if ind_problems:
        print("指标期望重算复核失败——中止：", file=sys.stderr)
        for p in ind_problems[:20]:
            print("  -", p, file=sys.stderr)
        return 1
    print("复核通过：重算基础列与真实落盘切片逐值一致（键集/直通列/前复权）")

    # ---- 落盘（先清空，避免残留旧分区）----
    if OUT_DIR.exists():
        shutil.rmtree(OUT_DIR)

    def sorted_by(table: pa.Table) -> pa.Table:
        idx = pc.sort_indices(table, sort_keys=[("symbol", "ascending"), ("date", "ascending")])
        return table.take(idx)

    files: dict[str, dict] = {}

    def write_part(rel_dir: str, table: pa.Table, rows: int) -> None:
        path = OUT_DIR / rel_dir / "part.parquet"
        path.parent.mkdir(parents=True, exist_ok=True)
        pq.write_table(table, path)
        files[rel_dir + "/part.parquet"] = {"rows": rows, "bytes": path.stat().st_size}

    kline = sorted_by(kline)
    enriched = sorted_by(enriched)
    for d in window:
        dsel = pc.equal(pc.field("date"), pa.scalar(d))
        write_part(f"seed/kline_daily/date={d}", kline.filter(dsel).select(KLINE_COLS),
                   kline.filter(dsel).num_rows)
        write_part(f"expected/kline_daily_enriched/date={d}", enriched.filter(dsel).select(ENRICHED_COLS),
                   enriched.filter(dsel).num_rows)

    adj_path = OUT_DIR / "seed" / "adj_factor" / "all.parquet"
    adj_sorted = adj.take(pc.sort_indices(
        adj, sort_keys=[("symbol", "ascending"), ("trade_date", "ascending")]))
    adj_path.parent.mkdir(parents=True, exist_ok=True)
    pq.write_table(adj_sorted, adj_path)
    files["seed/adj_factor/all.parquet"] = {"rows": adj_sorted.num_rows,
                                            "bytes": adj_path.stat().st_size}

    inst_path = OUT_DIR / "seed" / "instruments" / "instruments.parquet"
    inst_path.parent.mkdir(parents=True, exist_ok=True)
    inst_sorted = inst.take(pc.sort_indices(inst, sort_keys=[("symbol", "ascending")]))
    pq.write_table(inst_sorted, inst_path)
    files["seed/instruments/instruments.parquet"] = {"rows": inst_sorted.num_rows,
                                                     "bytes": inst_path.stat().st_size}

    ind_entry = write_expected_indicators(expected_ind)
    files[EXPECTED_INDICATORS_REL] = {"rows": ind_entry["rows"],
                                      "bytes": ind_entry["bytes"]}

    for rel, meta in files.items():
        meta["sha256_16"] = sha256(OUT_DIR / rel)

    manifest = {
        "generated_by": "scripts/testfix/generate-fixtures.py",
        "source_data_dir": str(args.tsp_data),
        "expectation_source": ("真实 TSP kline_daily_enriched 落盘切片（vendored "
                               "compute_enriched 的真实产物，见脚本 docstring 决策记录）"),
        "window": {"first": str(window[0]), "last": str(window[-1]),
                   "trading_days": len(window), "cap": WINDOW_DAYS},
        "symbols": SEED_SYMBOLS,
        "rows": {"kline": kline.num_rows, "enriched": enriched.num_rows,
                 "adj_factor": adj_sorted.num_rows, "instruments": inst_sorted.num_rows},
        "verify": {"rel_tol": REL_TOL, "result": "passed",
                   "checks": ["key-set", "raw/volume/amount passthrough",
                              "forward-adjusted OHLC", "consecutive limit up/down"]},
        "expected_indicators": {**ind_meta,
                                "cross_check_vs_stored": "passed",
                                "source": ("vendored compute_enriched(seed kline + adj_factor) "
                                           "真跑产出，见脚本 docstring 决策记录")},
        "files": dict(sorted(files.items())),
    }
    (OUT_DIR / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    total = sum(m["bytes"] for m in files.values())
    print(f"写入 {len(files)} 个 parquet（{total / 1024:.0f} KiB）→ {OUT_DIR}")
    print("manifest.json 已写入。请 git add 整个 fixtures/ 目录并提交（显式动作）。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
