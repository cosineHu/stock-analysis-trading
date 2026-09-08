"""票 M4-05 golden 生成器：真跑 vendored TSP 因子面产 Java 对拍期望。

数据来源（baseline e9359c4fa77e）:
  - app/factors/dsl.py        compile_formula（DSL 编译器 + Polars Expr 求值）
  - app/factors/registry.py   _CATALOG（77 因子目录）
  - app/strategy/scoring.py   scoring_value_expr（虚拟因子值表达式）
  - tests/test_factor_dsl.py  测试向量面板（原样复刻为 tsp 面板）

产物（backend/testfix/src/test/resources/factors/）:
  dsl-golden.json       算子/复合表达式逐值期望 + 错误码用例
  registry-golden.json  77 因子目录全字段快照（顺序 = FACTOR_COLUMNS 历史顺序）
  virtual-golden.json   52 虚拟因子值表达式逐值期望

用法: python scripts/testfix/generate_factor_dsl_golden.py <repo-root>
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

from app.factors.dsl import FACTOR_COLUMN, BASE_COLUMNS, compile_formula  # noqa: E402
from app.factors.registry import _CATALOG, all_factors, factor_dependencies  # noqa: E402
from app.strategy.scoring import scoring_value_expr  # noqa: E402


def spec_panel() -> pl.DataFrame:
    """主对拍面板：3 symbol x 12 日，含 NaN/null、并列值、负值、零分母边界。"""
    closes = {
        "AAA": [10.0, 11.0, 12.0, 13.0, 14.0, 15.0, 16.0, 17.0, 18.0, 19.0, 20.0, 21.0],
        # 并列值（截面 rank 平均秩 / ts_rank 边界）
        "BBB": [100.0, 95.0, 95.0, 90.0, 90.0, 85.0, 85.0, 80.0, 80.0, 75.0, 75.0, 70.0],
        # 中段 null（滚动窗口 null 污染 / if_else cond null → otherwise 分支）
        "CCC": [50.0, 50.5, 50.0, 50.0, None, 51.0, 52.0, 52.0, 53.0, 54.0, 55.0, 56.0],
    }
    days = []
    day = date(2026, 1, 5)
    while len(days) < 12:
        if day.weekday() < 5:
            days.append(day)
        day = day + timedelta(days=1)
    rows = []
    for symbol in ("AAA", "BBB", "CCC"):
        for i, close in enumerate(closes[symbol]):
            rows.append({
                "symbol": symbol,
                "date": days[i],
                "open": None if close is None else close - 0.5,
                "high": None if close is None else close + 1.0,
                "low": None if close is None else close - 1.0,
                "close": close,
                "volume": 1000.0 + i * 100.0 if not (symbol == "CCC" and i == 11) else None,
                "amount": None if close is None else (1000.0 + i * 100.0) * close,
                "turnover_rate": 2.0 + i * 0.1,
                "prev_close": None if i == 0 else closes[symbol][i - 1],
                "raw_close": None if close is None else close + 0.01,
            })
    return pl.DataFrame(rows).sort(["symbol", "date"])


def tsp_test_panel() -> pl.DataFrame:
    """tests/test_factor_dsl.py _panel() 原样复刻（2 symbol x 6 日）。"""
    rows = []
    for symbol, closes in (("A", [10.0, 11.0, 12.0, 13.0, 14.0, 15.0]),
                           ("B", [100.0, 90.0, 80.0, 70.0, 60.0, 50.0])):
        for index, close in enumerate(closes):
            rows.append({
                "symbol": symbol,
                "date": date(2026, 1, index + 1),
                "close": close,
                "volume": 1000.0 + index * 100,
                "amount": (1000.0 + index * 100) * close,
            })
    return pl.DataFrame(rows).sort(["symbol", "date"])


def virtual_panel() -> pl.DataFrame:
    """虚拟因子面板：全部依赖列合成值（250 日——最长窗口 240 可填满），
    含 warmup null 形态（ma/60 日极值/动量）与中段 null 污染行。"""
    n = 250
    rows = []
    closes = [10.0 + i * 0.03 + (0.4 if i % 7 == 0 else 0.0) for i in range(n)]
    closes[5] = None  # null 污染窗口（前置段污染、245 起最长 240 窗可恢复）
    for i in range(n):
        close = closes[i]
        prev = closes[i - 1] if i > 0 else None
        rows.append({
            "symbol": "V1",
            "date": date(2025, 1, 1) + timedelta(days=i),
            "open": None if close is None else close * 0.99,
            "high": None if close is None else close * (1.02 if i % 5 else 1.01),
            "low": None if close is None else close * (0.97 if i % 3 else 0.98),
            "close": close,
            "volume": None if i == 100 else 1_000_000.0 + i * 5_000.0,
            "amount": 8e7 + i * 1e6,
            "turnover_rate": 1.5 + (i % 11) * 0.2,
            "prev_close": prev,
            "consecutive_limit_ups": 1.0 if i % 23 in (5, 6) else 0.0,
            "ma5": None if i < 4 else 9.5 + i * 0.03,
            "ma10": None if i < 9 else 9.2 + i * 0.029,
            "ma20": None if i < 19 else 9.0 + i * 0.028,
            "ma30": None if i < 29 else 8.8 + i * 0.027,
            "ma60": None if i < 59 else 8.5 + i * 0.026,
            "ema5": 9.8 + i * 0.031,
            "ema10": 9.6 + i * 0.0305,
            "ema20": 9.4 + i * 0.03,
            "ema30": 9.2 + i * 0.0295,
            "ema60": 9.0 + i * 0.029,
            "macd_dif": 0.12 * math.sin(i * 0.7),
            "macd_dea": 0.08 * math.sin(i * 0.7 - 1),
            "macd_hist": 0.04 * math.cos(i * 0.5),
            "boll_upper": None if close is None else close * 1.05,
            "boll_lower": None if close is None else close * 0.95,
            "atr_14": 0.4 + (i % 9) * 0.01,
            "vol_ma5": None if i < 4 else 980_000.0 + i * 4_900.0,
            "vol_ma10": None if i < 9 or i == 100 else 960_000.0 + i * 4_800.0,
            "rsi_14": 45.0 + (i % 31) * 2.0,
            "momentum_20d": None if i < 20 else 0.05 + i * 0.0001,
            "momentum_60d": None if i < 60 else 0.10 + i * 0.0001,
            "amplitude": None if i < 1 else 0.03 + (i % 4) * 0.005,
            "kdj_k": 50.0 + (i % 17) * 2.0,
            "kdj_d": 48.0 + (i % 19) * 2.0,
            "high_60d": None if i < 59 else 11.0 + i * 0.03,
            "low_60d": None if i < 59 else 9.0 + i * 0.02,
        })
    return pl.DataFrame(rows)


def series_values(frame: pl.DataFrame) -> list:
    out = []
    for v in frame[FACTOR_COLUMN].to_list():
        if v is None:
            out.append(None)
        elif isinstance(v, float) and math.isnan(v):
            out.append(None)
        else:
            out.append(v)
    return out


def eval_formula(formula: str, panel: pl.DataFrame) -> dict:
    compiled = compile_formula(formula)
    assert compiled.ok, (formula, [e.to_dict() for e in compiled.errors])
    prepared = compiled.frame_transform(panel)
    assert prepared is not None, formula
    return {
        "formula": formula,
        "dependencies": sorted(compiled.dependencies),
        "referenced_factors": sorted(compiled.referenced_factors),
        "warmup_bars": compiled.warmup_bars,
        "cross_sectional": compiled.cross_sectional,
        "values": series_values(prepared),
    }


def main() -> None:
    out_dir = REPO / "backend" / "testfix" / "src" / "test" / "resources" / "factors"
    out_dir.mkdir(parents=True, exist_ok=True)

    main_panel = spec_panel()
    tsp_panel = tsp_test_panel()

    # ---- 1) DSL 算子逐值（主面板；每算子至少一例 + 复合/边界） ----
    main_cases = [
        "ts_mean(close, 3)",
        "ts_std(close, 4)",
        "ts_sum(volume, 3)",
        "ts_max(high, 3)",
        "ts_min(low, 3)",
        "ts_delay(close, 2)",
        "ts_delta(close, 1)",
        "ts_delta(close, 0)",
        "ts_rank(close, 5)",
        "ts_zscore(close, 5)",
        "ts_corr(close, volume, 5)",
        "ts_cov(close, volume, 5)",
        "ts_quantile(close, 5, 0.25)",
        "ts_quantile(close, 5, 0.5)",
        "ts_quantile(close, 5, 0.75)",
        "ts_quantile(close, 4, 0.3)",
        "decay_linear(close, 4)",
        "rank(close)",
        "rank(ts_delta(close, 0))",
        "zscore(close)",
        # 注: winsorize(close) 省略 k 的形态在 TSP dsl.py L322 实为 IndexError
        # （_check_call 对可选 k 未先判长度，与「k 可省略, 默认 3」注释相悖）——
        # golden 不收该形态，Java 侧按注释意图实现默认 k=3（port-trace 偏差登记）。
        "winsorize(close, 2)",
        "winsorize(ts_mean(close, 2), 1.5)",
        "power(close, 2)",
        "power(close, -1)",
        "power(close, 0.5)",
        "power(close, 0)",
        "clamp(close, 12, 18)",
        "clamp(close, 60, 90)",
        "if_else(close > 12, 1, 0)",
        "if_else(close > 12, close, 0 / 1)",
        "min(close, volume / 100)",
        "max(close, volume / 100)",
        "log(close)",
        "log(close - 12)",
        "abs(ts_delta(close, 1))",
        "sign(ts_delta(close, 1))",
        "sqrt(close - 9)",
        "close / (close - close)",
        "close / (close * 0) + 1",
        "close + 2 * 3",
        "-close",
        "(close + volume / 1000) / 2",
        "close > 11",
        "close > 11 and volume > 1200",
        "close > 100 or close < 20",
        "rank(ts_sum(close, 2))",
        "zscore(ts_mean(close, 2))",
        # 注: 嵌套截面 rank(zscore(ts_sum(close,2))) 在 TSP 实为未捕获
        # ColumnNotFoundError（with_columns 批量求值, 临时列阶段间不串行, L728）——
        # golden 只收单层截面←时序两阶段形态；Java 侧天然支持嵌套（port-trace 偏差）。
        "if_else(close > 12 and close < 20, 1, -1)",
    ]
    tsp_cases = [
        "ts_delay(close, 2)",
        "ts_mean(close, 2)",
        "rank(close)",
        "rank(ts_sum(close, 2))",
        "close / (close - close)",
        "if_else(close > 12, 1, 0)",
        "close + 2 * 3",
        "decay_linear(close, 3)",
        "ts_corr(close, volume, 3)",
        "log(close - 15)",
    ]

    dsl_doc = {
        "baseline": "e9359c4fa77e",
        "panels": {
            "main": panel_doc(main_panel),
            "tsp": panel_doc(tsp_panel),
        },
        "cases": [eval_formula(f, main_panel) for f in main_cases]
        + [eval_formula(f, tsp_panel) | {"panel": "tsp"} for f in tsp_cases],
        "errors": error_cases(),
    }
    write(out_dir / "dsl-golden.json", dsl_doc)

    # ---- 2) 注册表目录快照（顺序 = FACTOR_COLUMNS 历史顺序） ----
    registry_doc = {
        "baseline": "e9359c4fa77e",
        "base_columns": sorted(BASE_COLUMNS),
        "factors": [
            {
                "id": spec.id,
                "label": spec.label,
                "group": spec.group,
                "formula": spec.formula_text,
                "kind": spec.kind,
                "version": spec.version,
                "dependencies": sorted(spec.dependencies),
                "expanded_dependencies": sorted(factor_dependencies([spec.id])),
                "warmup_bars": spec.warmup_bars,
                "pit": spec.pit,
                "pit_source": spec.pit_source,
                "asset_types": sorted(spec.asset_types),
                "scale_free": spec.scale_free,
                "direction": spec.direction,
                "unit": spec.unit,
                "stability": spec.stability,
                "incremental_safe": spec.incremental_safe,
                "null_policy": spec.null_policy,
            }
            for spec in all_factors()
        ],
    }
    assert len(registry_doc["factors"]) == 77
    write(out_dir / "registry-golden.json", registry_doc)

    # ---- 3) 虚拟因子值表达式（scoring_value_expr 权威语义） ----
    v_panel = virtual_panel()
    virtual_doc = {"baseline": "e9359c4fa77e", "panel": panel_doc(v_panel), "factors": []}
    for spec in all_factors():
        if spec.kind != "virtual":
            continue
        expr = scoring_value_expr(v_panel.columns, spec.id)
        assert expr is not None, spec.id
        frame = v_panel.with_columns(expr.alias(FACTOR_COLUMN))
        virtual_doc["factors"].append({"id": spec.id, "values": series_values(frame)})
    assert len(virtual_doc["factors"]) == 52
    write(out_dir / "virtual-golden.json", virtual_doc)

    print(f"dsl cases: {len(dsl_doc['cases'])}, errors: {len(dsl_doc['errors'])}, "
          f"registry: {len(registry_doc['factors'])}, virtual: {len(virtual_doc['factors'])}")
    print(f"-> {out_dir}")


def panel_doc(panel: pl.DataFrame) -> dict:
    symbols = panel["symbol"].to_list()
    dates = [str(d) for d in panel["date"].to_list()]
    columns = {}
    for name in panel.columns:
        if name in ("symbol", "date"):
            continue
        columns[name] = [None if v is None or (isinstance(v, float) and math.isnan(v)) else v
                         for v in panel[name].to_list()]
    return {"symbols": symbols, "dates": dates, "columns": columns}


def error_cases() -> list:
    formulas = [
        "clos + 1",
        "foo(close)",
        "ts_mean(close)",
        "ts_mean(close, close)",
        "ts_mean(close, 1)",
        "ts_mean(close, 600)",
        "ts_quantile(close, 5, 1.5)",
        "ts_delay(close, -5)",
        "ts_delta(close, -1)",
        "power(close, 5)",
        "winsorize(close, 9)",
        "close / 0",
        "1 + 2",
        "close +",
        "(close",
        "close $ 1",
        "",
        "ts_mean(rank(close), 5)",
        "rank(ts_delta(close, -5))",
        "clamp(close, 5, 1)",
        "ts_mean(close, 2.5)",
        "   ",
        "not close",
        "and close",
        "close 1",
        "ts_quantile(close, 5)",
    ]
    # E006/E007 规模边界
    deep = "close"
    for _ in range(13):
        deep = f"({deep} + 1)"
    formulas.append(deep)
    formulas.append(" + ".join(["close"] * 120))
    cases = []
    for formula in formulas:
        compiled = compile_formula(formula)
        assert not compiled.ok, formula
        cases.append({
            "formula": formula,
            "codes": sorted({e.code for e in compiled.errors}),
            "first_code": compiled.errors[0].code,
            "first_offset": compiled.errors[0].offset,
        })
    return cases


def write(path: Path, doc: dict) -> None:
    path.write_text(json.dumps(doc, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"wrote {path} ({path.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
