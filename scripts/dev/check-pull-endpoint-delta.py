"""增量端点探测：本次 subtree pull（b8303417f→HEAD）新引入的前端 /api/* 调用中，
哪些后端没有对应端点——即 pull 造成的功能回退面（round 2 的 transfer/归档族、
策略池 v2 都是这个模式）。

对比基准：b8303417f:external/tick-stock-panel/frontend/... 的前端端点集合。
抽取逻辑在 `api_surface.py`（与另两个脚本共用）。
"""
import pathlib
import subprocess
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import api_surface as surface  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
BASE = 'b8303417f'
FE_PREFIX = 'external/tick-stock-panel/frontend/src'
# 基线提交 b8303417f 是「上游仓库」的提交（subtree squash 惯例），其树根 = 上游仓根，
# 无 external/tick-stock-panel/ 前缀——取基线时须剥前缀（backport-review-2026-11-09
# 记录的同一个坑：直接对 external/... 跑 diff 会误报全量新增）。
BASE_FE_PREFIX = 'frontend/src'
JAVA_ROOT = ROOT / 'backend'

# 基线：遍历 b8303417f 下的前端文件
base_files = subprocess.run(
    ['git', 'ls-tree', '-r', '--name-only', BASE, BASE_FE_PREFIX],
    cwd=ROOT, capture_output=True, text=True, encoding='utf-8').stdout.splitlines()
base = set()
for f in base_files:
    if not f.endswith(('.ts', '.tsx')) or '.test.' in f:
        continue
    blob = subprocess.run(['git', 'show', f'{BASE}:{f}'], cwd=ROOT,
                          capture_output=True, text=True, encoding='utf-8').stdout
    base |= set(surface.iter_api_paths(blob))

# 当前
cur = set(surface.frontend_endpoints(ROOT / FE_PREFIX))
be = surface.backend_endpoints(JAVA_ROOT)

added = cur - base
print(f'基线端点 {len(base)}  当前 {len(cur)}  新增 {len(added)}')
missing_added = sorted(e for e in added if not surface.covered(e, be))
print(f'\n=== 本次 pull 新增但后端缺失（{len(missing_added)}） ===')
for e in missing_added:
    print(' ', e)
