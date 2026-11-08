"""同步进程导入 vendored ext_data 兼容性测试（mining sidecar）。

场景：上游 app/services/ext_data.py 在模块导入期构造 anyio.CapacityLimiter(1)
（anyio 4.x 的 async-only 对象，构造要求事件循环上下文）。FastAPI 主进程在
asyncio 上下文中导入无事；mining worker 纯同步进程 → factor.py 延迟导入
ext_data 时抛 AsyncLibraryNotFoundError("unknown async library, or not in
async context")（2026-11-09 升级 TSP b8303417f 实测）。

修复：mining_worker.py 启动面把 anyio.CapacityLimiter 包成同步上下文惰性
兼容桩（worker 永不消费该 limiter——仅 async 面用；vendored 零修改协议不变）。

用法：python scripts/dev/test-mining-extdata-import-compat.py
  子进程 --unpatched 复现无补丁失败（非 0 退出）；主进程断言其失败 +
  导入 mining_worker 后 ext_data 导入成功且 CapacityLimiter 语义可用。
"""
from __future__ import annotations

import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
VENDORED = REPO_ROOT / "external" / "tick-stock-panel" / "backend"


def _import_ext_data() -> None:
    sys.path.insert(0, str(VENDORED))
    import app.services.ext_data as ext_data

    assert ext_data._EXT_IO_LIMITER is not None
    limiter = ext_data._EXT_IO_LIMITER
    total = getattr(limiter, "total_tokens", None)
    assert total == 1, f"CapacityLimiter total_tokens={total}"
    print("ext_data import OK; limiter:", type(limiter).__name__)


def main() -> int:
    reproduced = subprocess.run(
        [sys.executable, __file__, "--unpatched"],
        capture_output=True, text=True,
    )
    assert reproduced.returncode != 0, (
        "无补丁导入意外成功——上游已修复导入期 CapacityLimiter，可移除补丁\n"
        + reproduced.stdout)

    import importlib.util

    spec = importlib.util.spec_from_file_location(
        "mining_worker", REPO_ROOT / "scripts" / "sidecar" / "mining_worker.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    _import_ext_data()
    print("test-mining-extdata-import-compat: PASS")
    return 0


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--unpatched":
        _import_ext_data()   # 期望：AsyncLibraryNotFoundError → 非 0 退出
        sys.exit(0)
    sys.exit(main())
