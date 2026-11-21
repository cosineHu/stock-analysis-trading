#!/usr/bin/env python3
"""移动端路由/顶栏标题一致性守卫（M50，2026-11-21）。

MobileShell.tsx 的 TITLES 是一张手写映射：App.tsx 新增路由若忘记同步，
顶栏会静默回落成「量化工作台」——页面能开、标题错，不报错、构建绿、测试
也不覆盖（本仓移动前端无单测）。M50 实证：lab/regime/artifacts/backtest
四页经「我的 → 更多功能」/市场磁贴可达，却一直显示通用标题。

本守卫机械对账两端：
  A. route-without-title：真实路由（排除 index/*/login 无壳页）未配标题；
  B. title-without-route：TITLES 里的键已无对应路由（删页后的僵尸条目）。

用法：
  python -I scripts/dev/check-mobile-route-titles.py          # 报告
  python -I scripts/dev/check-mobile-route-titles.py --check  # 有漂移 exit 1
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
APP = ROOT / 'frontend' / 'mobile' / 'src' / 'App.tsx'
SHELL = ROOT / 'frontend' / 'mobile' / 'src' / 'layouts' / 'MobileShell.tsx'

# 无壳/通配路由：login 有自己的整页布局，index 是 '/' 别名，'*' 是重定向兜底
EXEMPT = {'index', '*', 'login'}


def routes(app_src: str) -> set[str]:
    return set(re.findall(r'<Route\s+path="([^"]+)"', app_src))


def titles(shell_src: str) -> set[str]:
    return set(re.findall(r"'/([\w-]*)':\s*'", shell_src))


def main() -> int:
    if not APP.exists() or not SHELL.exists():
        print('error: mobile App.tsx / MobileShell.tsx not found', file=sys.stderr)
        return 2
    r = routes(APP.read_text(encoding='utf-8'))
    t = titles(SHELL.read_text(encoding='utf-8'))
    effective = {x for x in r if x not in EXEMPT}
    missing = sorted(effective - t)
    stale = sorted(t - effective - {''})  # '' 即 '/' 首页

    print(f'mobile routes: {len(effective)}  titles: {len(t)}')
    if missing:
        print('route-without-title（顶栏会回落成通用标题）:', ', '.join('/' + x for x in missing))
    if stale:
        print('title-without-route（僵尸条目）:', ', '.join('/' + x for x in stale))
    if not missing and not stale:
        print('OK: 路由与顶栏标题逐项对齐')
        return 0
    return 1 if '--check' in sys.argv else 0


if __name__ == '__main__':
    sys.exit(main())
