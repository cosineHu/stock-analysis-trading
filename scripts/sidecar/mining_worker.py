"""受管 mining sidecar worker（M4.5 票01 / ADR-0007 首个落地）。

组装层 = vendored TSP ``backend/app/backtest/worker.py`` 的 ``_worker_entry``
（mining 分支，178-282 行）去 mp 化：单进程直跑，不 spawn、不 import
fastapi/pydantic、不改 vendored 任何文件（sys.path 注入后 import 原码）。

进程协议（stdout 为唯一事件通道，全部 UTF-8 JSONL，逐行 flush）：
  stdin  : payload JSON 信封（读至 EOF——票03 门房写完即须关 stdin）
           {"run_id": str,
            "data_dir": str,                      # TSP 兼容 DATA_DIR
            "payload": {...MiningStartRequest 字段...},
            "cancel_file": str,                   # 取消信号文件路径
            "data_fingerprint": {...}?}           # 至少含 generation；也可放 payload 内
  stdout : 每行一个事件——
           {"type":"progress","payload":{...}}   # run_mining_runtime progress_cb 透传
           {"type":"result","payload":{...}}     # 终态（末行）：紧凑 summary + worker 遥测
           {"type":"error","message":...,"traceback":...}  # 失败终态（末行）
  退出码 : 0 = succeeded / succeeded_with_budget_exhausted / cancelled（协作取消）
           非 0 = failed（异常，末行为 error 行）

RunStore 文件形态与 TSP 原码一致（sidecar 原生，审计/大产物）：
  DATA_DIR/research/mining/runs/{run_id}/
    manifest.json（MiningRunStore.create/transition_status）
    summary.json（progress 镜像 + 终态 summary）
    events.jsonl（progress/终态审计镜像）
    artifacts/{factors,correlation,candidates,folds}.parquet

取消 = 轮询取消信号文件存在性（协作退出，不依赖进程强杀）；Java 侧超时上限
（app.mining.run-timeout-minutes）到期由门房 destroy 进程（票03）。
"""
from __future__ import annotations

import json
import os
import sys
import threading
import time
import traceback
from contextlib import suppress
from pathlib import Path
from typing import Any

# stdout 是事件协议通道：强制 UTF-8（Windows 默认 cp936 会炸中文事件文案），
# 日志一律走 stderr（stdlib logging 与 vendored 模块的 logger 均不污染 stdout）。
for _stream in (sys.stdout, sys.stderr):
    with suppress(Exception):
        _stream.reconfigure(encoding="utf-8", errors="replace")

REPO_ROOT = Path(__file__).resolve().parents[2]
VENDORED_BACKEND = Path(
    os.environ.get("MINING_SIDECAR_BACKEND")
    or (REPO_ROOT / "external" / "tick-stock-panel" / "backend")
)
STRATEGY_CUSTOM_SUBDIRS = ("strategies/custom", "strategies/ai", "strategies/composite")


def _bootstrap_vendored() -> None:
    """sys.path 注入 vendored backend + 独立包（幂等）——必须先于任何 app.* import。

    **v0.4.1 起必须注入 packages/***：上游把回测引擎从 `app.backtest` 内部模块
    拆成了独立 Python 包（`tivelo-backtest`/`tivelo-data`/`tivelo-contracts`/
    `tivelo-extensions`/`tivelo-market-cn`，`src/` 布局）。`app.backtest.engine`
    现在 `from tivelo_backtest.legacy.simulator import ...`——只注入 `backend/`
    会 `ModuleNotFoundError: No module named 'tivelo_backtest'`，worker 直接退出
    码 1（M100 升级后全量回归 3 个 mining 测试红的根因）。
    """
    for path in _vendored_paths():
        text = str(path)
        if text not in sys.path:
            sys.path.insert(0, text)


def _vendored_paths() -> list[Path]:
    """vendored 根 + 独立包 src 目录（存在才收——旧版 vendor 无 packages/）。"""
    paths = [VENDORED_BACKEND]
    packages_dir = VENDORED_BACKEND.parent / "packages"
    if packages_dir.is_dir():
        for pkg in sorted(packages_dir.iterdir()):
            src = pkg / "src"
            if src.is_dir():
                paths.append(src)
    return paths


def _patch_enriched_scan_compat() -> None:
    """混合分区扫描兼容（app.parquet 目标 schema 放宽，vendored 零修改）。

    上游 python 历史分区 consecutive_limit_ups/downs 带 UINT_32 注解，本仓
    Java Avro 写入为 plain INT32——vendored ENRICHED_STORAGE_SCHEMA 固定
    UInt32 目标，Int32→UInt32 严格 cast 拒绝 → 面板加载失败被吞成 "mining
    date range contains no enriched data"。两列目标放宽 Int64 + integer_cast
    =upcast：Int32/UInt32 均无损加宽；浮点/日期列精确匹配不受影响。必须先于
    engine 等 app 模块的 `from app.parquet import ...` 绑定执行。
    """
    import polars as pl

    from app import parquet as app_parquet

    app_parquet.ENRICHED_STORAGE_SCHEMA["consecutive_limit_ups"] = pl.Int64
    app_parquet.ENRICHED_STORAGE_SCHEMA["consecutive_limit_downs"] = pl.Int64
    original_scan = app_parquet.scan_enriched_parquet

    def scan_enriched_int64_compat(source: Any, **kwargs: Any) -> Any:
        kwargs["cast_options"] = pl.ScanCastOptions(integer_cast="upcast")
        return original_scan(source, **kwargs)

    app_parquet.scan_enriched_parquet = scan_enriched_int64_compat
    _stderr_log("enriched scan compat: limit-streak columns widened to Int64 "
                "(mixed UINT_32/INT32 partitions)")


def _patch_anyio_sync_import_compat() -> None:
    """同步进程导入 vendored ext_data 兼容（anyio.CapacityLimiter 惰性桩）。

    上游 app/services/ext_data.py 在模块导入期构造 anyio.CapacityLimiter(1)
    （anyio 4.x async-only 对象，构造要求事件循环上下文）——FastAPI 主进程
    在 asyncio 上下文导入无事；本 worker 纯同步进程，factor.py 延迟导入
    ext_data 时抛 AsyncLibraryNotFoundError。该 limiter 仅 async 面
    （to_thread.run_sync limiter=）消费，worker 永不触及——启动面包一层
    惰性代理：事件循环内走原实现，同步上下文退化为线程锁桩（vendored
    零修改协议不变）。
    """
    import threading

    import anyio

    real_limiter = anyio.CapacityLimiter

    class _SyncCapacityLimiter:
        """无事件循环上下文时的最小同步替身（anyio CapacityLimiter 同名面）。"""

        def __init__(self, total_tokens: int) -> None:
            self._lock = threading.Lock()
            self.total_tokens = total_tokens
            self.borrowed_tokens = 0

        @property
        def available_tokens(self) -> int:
            return self.total_tokens - self.borrowed_tokens

        def acquire_nowait(self) -> None:
            self._lock.acquire()
            self.borrowed_tokens += 1

        def release(self) -> None:
            self.borrowed_tokens = max(0, self.borrowed_tokens - 1)
            self._lock.release()

        def set_total_tokens(self, value: int) -> None:
            self.total_tokens = value

        async def acquire(self) -> None:   # pragma: no cover - async 面走原实现
            raise RuntimeError("sync shim has no event loop")

    class _LazyCapacityLimiter:
        """按上下文分流：事件循环内原装，同步上下文惰性桩。"""

        def __new__(cls, total_tokens: int):  # noqa: D102
            try:
                import sniffio

                sniffio.current_async_library()
                return real_limiter(total_tokens)
            except Exception:
                return _SyncCapacityLimiter(total_tokens)

    anyio.CapacityLimiter = _LazyCapacityLimiter
    _stderr_log("anyio compat: CapacityLimiter wrapped for sync import context "
                "(vendored ext_data module-level limiter)")


_bootstrap_vendored()


def _stderr_log(message: str) -> None:
    print(f"[mining_worker] {message}", file=sys.stderr, flush=True)


# 启动面补丁——先于 main 内任何 engine/runtime/factor 的 from-import 绑定
#（导入即生效；stderr 日志函数已就绪）
_patch_enriched_scan_compat()
_patch_anyio_sync_import_compat()


def emit(event: dict[str, Any]) -> None:
    """stdout 事件行（JSONL，逐行 flush——Java 读线程按行解析）。"""
    sys.stdout.write(
        json.dumps(event, ensure_ascii=False, allow_nan=False, default=str) + "\n"
    )
    sys.stdout.flush()


# os._exit（ExitProcess）与仍在收尾的 polars/duckdb 原生线程竞争时会产生
# 0xC0000005 硬崩溃。两种退出策略按场景分用：
#   - 常规路径（终态已完整、无被打断的原生扫描）：短暂静默后硬退——跳过
#     解释器 teardown（numba/DuckDB DLL 卸载在 Windows 可达数十秒）。
#   - 取消路径（run_mining_runtime 以异常中断了进行中的原生扫描，线程状态
#     残留）：必须走解释器优雅退出（正确的 DLL detach），否则硬退高概率
#     0xC0000005（实测 ~20-50%）；watchdog 兜底优雅退出卡死（TSP worker.py
#     记录的 Windows teardown 数十秒场景）——事件均已 flush，硬退不丢终态。
_EXIT_QUIESCE_SECONDS = 1.0
_EXIT_WATCHDOG_SECONDS = 15.0


def exit_process(exit_code: int, *, graceful: bool = False) -> None:
    with suppress(Exception):
        sys.stdout.flush()
        sys.stderr.flush()
    if graceful:
        watchdog = threading.Timer(
            _EXIT_WATCHDOG_SECONDS, os._exit, args=(exit_code,)
        )
        watchdog.daemon = True
        watchdog.start()
        raise SystemExit(exit_code)
    time.sleep(_EXIT_QUIESCE_SECONDS)
    os._exit(exit_code)


class _PeakRssSampler:
    """进程峰值 RSS 采样器（worker.py:31-82 缩版，去 mp 后同款相位语义）。

    run_mining_runtime 只依赖 reset_phase()/phase_peak_rss_bytes()（相位 RSS），
    stop() 由本 worker 收尾时取全任务峰值。
    """

    def __init__(self, interval_seconds: float = 0.05) -> None:
        import psutil

        if interval_seconds <= 0:
            raise ValueError("RSS sample interval must be positive")
        self._process = psutil.Process(os.getpid())
        self._interval_seconds = float(interval_seconds)
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._sample, daemon=True)
        self._lock = threading.Lock()
        self._started = False
        current = int(self._process.memory_info().rss)
        self.peak_rss_bytes = current
        self._phase_peak_rss_bytes = current

    def start(self) -> None:
        if self._started:
            raise RuntimeError("RSS sampler has already started")
        self._started = True
        self._thread.start()

    def stop(self) -> int:
        if self._started:
            self._stop.set()
            self._thread.join(timeout=1.0)
        self._record_current()
        return self.peak_rss_bytes

    def reset_phase(self) -> None:
        current = int(self._process.memory_info().rss)
        with self._lock:
            self._phase_peak_rss_bytes = current

    def phase_peak_rss_bytes(self) -> int:
        self._record_current()
        with self._lock:
            return self._phase_peak_rss_bytes

    def _record_current(self) -> None:
        current = int(self._process.memory_info().rss)
        with self._lock:
            self.peak_rss_bytes = max(self.peak_rss_bytes, current)
            self._phase_peak_rss_bytes = max(self._phase_peak_rss_bytes, current)

    def _sample(self) -> None:
        while not self._stop.wait(self._interval_seconds):
            self._record_current()


class CancelFileWatch:
    """取消信号文件哨兵：同时满足 callable（mining runtime _raise_if_cancelled）
    与 ``is_set()``（回测/矩阵加载 cancel_event）两种消费协议。"""

    def __init__(self, path: Path) -> None:
        self._path = path

    def is_set(self) -> bool:
        return self._path.is_file()

    def __call__(self) -> bool:
        return self._path.is_file()


def _strategy_dirs(data_dir: Path) -> list[Path]:
    """worker.py 同款目录面（b8303417f 起内置策略去内置化 → research 目录面）：
    vendored strategy/research（挖掘运行时硬依赖 factor_rank_research 基准策略）
    + DATA_DIR 三个自定义族。旧 builtin/ 仅剩兼容转发壳（import sys 被策略安全
    扫描拒绝），不再扫描。"""
    return [
        VENDORED_BACKEND / "app" / "strategy" / "research",
        *(data_dir / sub for sub in STRATEGY_CUSTOM_SUBDIRS),
    ]


def build_runtime(data_dir: Path):
    """上游 worker.py:184-204 最小面（mining 分支所需）：service + strategy_engine。

    sys.path 注入 vendored backend 后 import 原码；自定义/复合因子 (uf_/cf_)
    与扩展数据因子 (ext_) 经上游 {@code load_runtime_registry} 一并装载——
    <b>该函数先 ensure_synced 再 load_into_registry</b>：顺序是语义的一部分，
    自定义因子若引用 ext_ 列，扩展列必须先注册才能通过编译（先 load 后 sync
    会让这类因子以「未知列」被静默跳过）。单个定义失败只告警不阻塞启动。
    返回 (store, service, strategy_engine)——store 供调用方收尾关闭 DuckDB。
    """
    _bootstrap_vendored()
    from app.backtest.engine import BacktestEngine
    from app.backtest.strategy import StrategyBacktestService
    from app.factors.store import load_runtime_registry
    from app.strategy import config as strategy_config
    from app.strategy.engine import StrategyEngine
    from app.tickflow.repository import DataStore, KlineRepository

    store = DataStore(data_dir)
    repo = KlineRepository(store)
    # ext 同步失败不应阻塞基础挖掘面（无 ext 因子的请求照常可用）；
    # load 阶段逐定义 fail-open 由上 loader 内部保证。
    try:
        loaded = load_runtime_registry(data_dir)
        if loaded:
            _stderr_log(f"custom factors loaded into registry: {loaded}")
    except Exception as exc:   # noqa: BLE001——ext 因子缺席不应阻塞基础挖掘面
        _stderr_log(f"ext factors ensure_synced skipped: {exc}")
        from app.factors.store import load_into_registry

        loaded = load_into_registry(data_dir)
        if loaded:
            _stderr_log(f"custom factors loaded into registry (without ext): {loaded}")
    strategy_engine = StrategyEngine(
        strategy_dirs=_strategy_dirs(data_dir),
        override_loader=lambda sid: strategy_config.load_override(data_dir, sid),
    )
    service = StrategyBacktestService(BacktestEngine(repo), strategy_engine)
    return store, service, strategy_engine


def ensure_manifest(store, run_id: str, request: dict[str, Any], fingerprint: Any):
    """复刻 TSP 门房（api 层）的 run 预登记：manifest 缺失则 create。

    run_mining_runtime 的 register_artifact 依赖 manifest 存在（TSP 中由
    MiningManager.start 预创建，sidecar 中该职责并入本 worker）。
    已存在的 run（重跑同 run_id）保持原状，返回 (manifest_or_None, created)。
    """
    from app.services.mining_jobs import MiningRunStore

    existing = store.get(run_id)
    if existing is not None:
        return existing, False
    return store.create(request, fingerprint, run_id=run_id), True


def run(envelope: dict[str, Any]) -> int:
    """主装配：信封解析 → 组装 → run_mining_runtime → 终态落盘/出线。"""
    from app.backtest.mining_runtime import MiningRuntimeCancelledError, run_mining_runtime
    from app.services.mining_jobs import MiningRunStore

    run_id = str(envelope.get("run_id") or "")
    data_dir = Path(envelope.get("data_dir") or "")
    payload_in = envelope.get("payload")
    if not run_id or not data_dir.name or not isinstance(payload_in, dict):
        emit({"type": "error", "message": "envelope requires run_id, data_dir and payload"})
        return 1
    cancel_file = Path(envelope.get("cancel_file") or f"{run_id}.cancel")
    # data_fingerprint 顶层或 payload 内二选一（Java 门房票03 固化顶层）。
    fingerprint = envelope.get("data_fingerprint")
    if fingerprint is None:
        fingerprint = payload_in.get("data_fingerprint")
    request_fields = {k: v for k, v in payload_in.items() if k != "data_fingerprint"}

    store = MiningRunStore(data_dir)
    runtime_payload = {
        "run_id": run_id,
        "request": request_fields,
        "data_fingerprint": fingerprint,
    }

    sampler = _PeakRssSampler()
    sampler.start()
    started = time.perf_counter()
    app_store = None
    exit_code = 1
    graceful_exit = False
    try:
        app_store, service, strategy_engine = build_runtime(data_dir)

        manifest, created = ensure_manifest(store, run_id, request_fields, fingerprint)
        if created:
            store.append_event(run_id, "queued", {"status": "queued", "source": "sidecar"})
        with suppress(Exception):
            store.transition_status(run_id, "running")
        with suppress(Exception):
            store.append_event(run_id, "running", {"status": "running"})

        def _progress(message: dict) -> None:
            emit({"type": "progress", "payload": message})
            # RunStore 审计镜像（TSP MiningManager._record_progress 同款职责，
            # 由 sidecar 承担——manager 不随 sidecar 进程存在）。
            with suppress(Exception):
                store.append_event(run_id, "progress", message)
                store.write_summary(run_id, {"progress": message})

        result = run_mining_runtime(
            runtime_payload,
            data_dir=data_dir,
            service=service,
            strategy_engine=strategy_engine,
            progress_cb=_progress,
            cancel_check=CancelFileWatch(cancel_file),
            rss_sampler=sampler,
        )
        if not isinstance(result, dict):
            raise TypeError("mining runtime result must be a compact dict")

        serialization_started = time.perf_counter()
        serialized_bytes = len(
            json.dumps(result, ensure_ascii=False, default=str).encode("utf-8")
        )
        serialization_ms = round((time.perf_counter() - serialization_started) * 1000, 1)
        peak_rss = sampler.stop()
        result["worker"] = {
            "pid": os.getpid(),
            "peak_rss_bytes": peak_rss,
            "final_rss_bytes": int(sampler._process.memory_info().rss),
            "serialization_ms": serialization_ms,
            "serialized_result_bytes": serialized_bytes,
            "task_elapsed_ms": round((time.perf_counter() - started) * 1000, 1),
        }
        status = str(result.get("status") or "succeeded")
        with suppress(Exception):
            store.write_summary(run_id, result)
            store.transition_status(run_id, status)
            store.append_event(run_id, status, {"status": status})
        emit({"type": "result", "payload": result})
        exit_code = 0
    except MiningRuntimeCancelledError:
        # 协作取消：终态 cancelled + 退出码 0（问题单口径），末行仍出 result 线。
        with suppress(Exception):
            sampler.stop()
        cancelled_summary = {
            "run_id": run_id,
            "status": "cancelled",
            "elapsed_ms": round((time.perf_counter() - started) * 1000, 1),
            "peak_rss_bytes": sampler.peak_rss_bytes,
        }
        with suppress(Exception):
            store.write_summary(run_id, cancelled_summary)
            store.transition_status(run_id, "cancelled")
            store.append_event(run_id, "cancelled", {"status": "cancelled"})
        emit({"type": "result", "payload": cancelled_summary})
        exit_code = 0
        graceful_exit = True
    except BaseException as exc:  # noqa: BLE001 - 与 worker.py 同口径：终态必须出线
        with suppress(Exception):
            sampler.stop()
        message = str(exc)
        with suppress(Exception):
            store.transition_status(run_id, "failed", error=message[:2000])
            # 上游同形：事件 type="error"、载荷键 message（mining_manager.py:258-263）
            store.append_event(run_id, "error", {"status": "failed", "message": message[:2000]})
        emit({
            "type": "error",
            "message": message,
            "traceback": traceback.format_exc(),
        })
        exit_code = 1
    finally:
        if app_store is not None:
            with suppress(Exception):
                app_store.db.close()
        # 终态线已 flush；常规路径跳过解释器 teardown（numba/DuckDB DLL 卸载
        # 在 Windows 可达数十秒，worker.py:271-282 同款 rationale），静默后硬退；
        # 取消路径走优雅退出（打断的原生扫描需正确 DLL detach，防 0xC0000005），
        # watchdog 兜底优雅退出卡死。
        exit_process(exit_code, graceful=graceful_exit)


def main() -> None:
    raw = sys.stdin.read()
    try:
        envelope = json.loads(raw)
        if not isinstance(envelope, dict):
            raise ValueError("envelope must be a JSON object")
    except ValueError as exc:
        emit({"type": "error", "message": f"invalid stdin payload JSON: {exc}"})
        exit_process(1)
    _stderr_log(f"mining run start: run_id={envelope.get('run_id')}")
    # 兜底 run() 返回码：信封校验失败线已出，进程不得以 0 退出（审查 B1）
    raise SystemExit(run(envelope))


if __name__ == "__main__":
    main()
