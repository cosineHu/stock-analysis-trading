"""一次性端点对表：vendor 前端 /api/* 调用 vs Java 后端已挂载端点。

目的：本轮两次踩到「vendor 前端已调、后端没有 → 功能失效」（transfer/归档族、
策略池 v2）。此脚本把差异面一次性列全，避免逐族发现。

抽取逻辑在 `api_surface.py`（与另两个脚本共用），那里记录了为什么不能只用正则。
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import api_surface as surface  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
FE_ROOT = ROOT / 'external/tick-stock-panel/frontend/src'
JAVA_ROOT = ROOT / 'backend'

fe = surface.frontend_endpoints(FE_ROOT)
be = surface.backend_endpoints(JAVA_ROOT)

print(f'frontend endpoints: {len(fe)}')
print(f'backend endpoints:  {len(be)}')

missing = sorted(e for e in fe if not surface.covered(e, be))
print(f'\n=== 前端调用但后端无端点（{len(missing)}） ===')
for e in missing:
    print(' ', e)
