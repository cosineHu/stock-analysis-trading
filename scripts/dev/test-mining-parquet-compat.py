"""混合分区 enriched 扫描兼容性测试（mining sidecar 数据面）。

场景：上游 python 历史分区（consecutive_limit_ups 带 UINT_32 注解）与本仓
Java Avro 写入分区（plain INT32）混存同一 kline_daily_enriched 目录——
vendored scan_enriched_parquet 固定 UInt32 目标 schema，Int32/UInt32 互转
均被严格 cast 拒绝 → mining run 报 "mining date range contains no enriched
data"（2026-09-15 生产实测）。

修复：mining_worker.py 启动面把两列目标放宽 Int64 + integer_cast=upcast
（两种来源都无损加宽；vendored 文件零修改协议不变）。

用法：python scripts/dev/test-mining-parquet-compat.py
  子进程 --unpatched 复现无补丁失败（非 0 退出）；主进程断言其失败 +
  导入 mining_worker 后双源扫描成功（值无损、目标 Int64）。
"""
from __future__ import annotations

import subprocess
import sys
from datetime import date
from pathlib import Path
from tempfile import mkdtemp

REPO_ROOT = Path(__file__).resolve().parents[2]
VENDORED = REPO_ROOT / "external" / "tick-stock-panel" / "backend"


def _scan_and_collect() -> None:
    import polars as pl

    root = Path(mkdtemp(prefix="mining-parquet-compat-"))
    for name, value in (("part_upstream.parquet", 3), ("part_java.parquet", 7)):
        df = pl.DataFrame(
            {"symbol": ["600001.SH"], "date": [date(2025, 1, 6)],
             "consecutive_limit_ups": [value]},
            schema_overrides={"consecutive_limit_ups": (
                pl.UInt32 if name.endswith("upstream.parquet") else pl.Int32)},
        )
        df.write_parquet(root / name)
    sys.path.insert(0, str(VENDORED))
    from app.parquet import scan_enriched_parquet

    lf = scan_enriched_parquet(str(root / "*.parquet"))
    rows = lf.sort("consecutive_limit_ups").collect()
    assert rows.height == 2, rows
    assert rows["consecutive_limit_ups"].to_list() == [3, 7]
    print("scan OK:", rows.to_dicts())


def main() -> int:
    # 无补丁面：vendored 原码对混合分区必须失败（bug 复现锚——若上游某天
    # 自己放宽了，此断言失败提示本测试与补丁可整体退役）
    reproduced = subprocess.run(
        [sys.executable, __file__, "--unpatched"],
        capture_output=True, text=True,
    )
    assert reproduced.returncode != 0, (
        "无补丁扫描意外成功——混合分区 bug 已在上游消失，可移除补丁与本测试\n"
        + reproduced.stdout)

    # 补丁面：导入 mining_worker（导入即生效）→ 双源扫描成功
    import importlib.util

    spec = importlib.util.spec_from_file_location(
        "mining_worker", REPO_ROOT / "scripts" / "sidecar" / "mining_worker.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    _scan_and_collect()
    print("test-mining-parquet-compat: PASS")
    return 0


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--unpatched":
        _scan_and_collect()   # 期望：严格 cast 拒绝 → 非 0 退出
        sys.exit(0)
    sys.exit(main())
