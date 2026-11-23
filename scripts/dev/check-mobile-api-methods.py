#!/usr/bin/env python3
"""移动端 API 调用 × 后端路由的「路径 / 方法」静态对账。

## 为什么需要

`apiPost('/x')` 打到 `@PutMapping("/x")` 会得 405。若前端是 fire-and-forget
（`catch {}` 静默，如助手会话同步那种），缺陷就**永久隐形**：本地 localStorage
看着一切正常，只有换设备或跨端同步时才暴露，而且没有任何报错线索。

M103 就是这么发现两处真实缺陷的（会话同步 POST↔PUT 错配）。本脚本把这类
问题变成静态可查——不需要起服务、不需要真机。

## 判据

对每条移动端调用，按以下顺序判定：

1. 路径精确命中后端路由且 verb 匹配 → 通过；
2. 路径精确命中但 verb 不匹配 → `METHOD-MISMATCH`（**这是真缺陷**）；
3. 路径不精确命中，但把 `*`（路径参数）当通配能匹配上 → 再判 verb；
4. 都不中 → `PATH-NOT-FOUND`（可能是真缺口，也可能是抽取噪声，需人工看）。

## 已知抽取口径（改脚本前先读）

- **后端**：方法级路径无论是否以 `/` 开头，Spring 都拼在类级 `@RequestMapping`
  基路径之后（不是绝对路径覆盖）。
- **前端**：`client.request()` 自动补 `/api` 前缀（native/浏览器两模式统一），
  所以源码写 `/watchlist` 实际打 `/api/watchlist`。
- **模板串**：`${x}` 无法静态判定是 query 拼接还是路径参数，两种语义都试一遍
  （A 去掉插值 / B 换成 `/*`），任一命中即算对齐。
- **嵌套反引号**：`/rps/rotation${qs ? `?${qs}` : ''}` 会让正则提前收尾，此时
  截断到未闭合的 `${`（插值在串尾，前缀就是真实路径）。

## 用法

    python scripts/dev/check-mobile-api-methods.py           # 报表
    python scripts/dev/check-mobile-api-methods.py --check   # 有可疑即 exit 1

退出码：0 无可疑；1 有可疑（`--check` 时）。
"""
from __future__ import annotations

import argparse
import collections
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]


def norm(path: str) -> str:
    """归一：去 query、去尾斜杠、`{param}` → `*`。"""
    path = path.split('?')[0].rstrip('/')
    path = re.sub(r'\{[^}]*\}', '*', path)
    return path or '/'


def backend_routes() -> dict[str, set[str]]:
    """path -> {verb}，抽自全部 Java 控制器的 @*Mapping。"""
    by_verb: dict[str, set[str]] = collections.defaultdict(set)

    for f in ROOT.glob('backend/*/src/main/java/**/*.java'):
        try:
            src = f.read_text(encoding='utf-8')
        except OSError:
            continue
        m = re.search(r'@RequestMapping\(\s*(?:value\s*=\s*|path\s*=\s*)?"([^"]+)"', src)
        base = (m.group(1) if m else '').rstrip('/')

        found = False
        for mm in re.finditer(
            r'@(Get|Post|Put|Delete|Patch)Mapping\s*\(\s*'
            r'(?:value\s*=\s*|path\s*=\s*)?(?:\{)?\s*"([^"]*)"',
            src,
        ):
            verb, sub = mm.group(1).upper(), mm.group(2)
            # Spring 语义：方法级路径（无论是否以 / 开头）拼在类级基路径之后
            by_verb[verb].add(norm(base + sub if sub else base))
            found = True
        for mm in re.finditer(r'@(Get|Post|Put|Delete)Mapping\s*(?!\()', src):
            if base:
                by_verb[mm.group(1).upper()].add(norm(base))
                found = True
        if not found and base:
            for v in ('GET', 'POST', 'PUT', 'DELETE'):
                by_verb[v].add(norm(base))

    out: dict[str, set[str]] = collections.defaultdict(set)
    for verb, paths in by_verb.items():
        for p in paths:
            out[p].add(verb)
    return out


def mobile_calls() -> list[tuple[str, str, list[str]]]:
    """(文件, verb, [候选路径…])，抽自 frontend/mobile/src 的 apiGet/Post/Put/Delete。"""
    calls: list[tuple[str, str, list[str]]] = []
    pat = r"""api(Get|Post|Put|Delete)\s*(?:<[^>]*>)?\(\s*([`'"])((?:(?!\2).)*)\2"""

    for f in ROOT.glob('frontend/mobile/src/**/*.ts*'):
        try:
            src = f.read_text(encoding='utf-8')
        except OSError:
            continue
        for mm in re.finditer(pat, src, re.S):
            verb, raw = mm.group(1).upper(), mm.group(3)

            # 嵌套反引号导致正则提前收尾 → 截到未闭合的 ${
            if raw.count('${') > raw.count('}'):
                raw = raw[: raw.rfind('${')]

            # 两种插值语义各试一次
            no_interp = re.sub(r'\$\{[^{}]*(?:\{[^{}]*\}[^{}]*)*\}', '', raw)
            as_param = re.sub(r'(?<=[^/])\$\{[^{}]*(?:\{[^{}]*\}[^{}]*)*\}', '/*', raw)
            as_param = re.sub(r'\$\{[^{}]*(?:\{[^{}]*\}[^{}]*)*\}', '*', as_param)

            cands: list[str] = []
            for c in (no_interp, as_param):
                c = c.split('?')[0]
                c = re.sub(r'/+', '/', c).rstrip('/')
                if not c:
                    continue
                if not c.startswith('/'):
                    c = '/' + c
                if not c.startswith('/api'):
                    c = '/api' + c
                c = norm(c)
                if c not in cands:
                    cands.append(c)
            if cands:
                calls.append((f.relative_to(ROOT).as_posix(), verb, cands))

    return calls


def verdict_for(verb: str, paths: list[str], routes: dict[str, set[str]]):
    """返回 None（通过）或 (verb, path, 原因)。"""
    mismatch = None
    for path in paths:
        if path in routes:
            if verb in routes[path]:
                return None
            mismatch = (verb, path, 'METHOD-MISMATCH -> ' + ','.join(sorted(routes[path])))
            continue
        # 通配模糊匹配（路径参数被写成 *）
        cand = [k for k in routes if re.fullmatch(re.escape(k).replace(r'\*', '[^/]*'), path)]
        if cand:
            verbs: set[str] = set().union(*(routes[c] for c in cand))
            if verb in verbs:
                return None
            mismatch = (verb, path, 'METHOD-MISMATCH -> ' + ','.join(sorted(verbs)))
        elif mismatch is None:
            mismatch = (verb, path, 'PATH-NOT-FOUND')
    return mismatch


def main() -> int:
    ap = argparse.ArgumentParser(description='移动端 API 方法 × 后端路由静态对账')
    ap.add_argument('--check', action='store_true', help='有可疑即 exit 1（供 CI 用）')
    args = ap.parse_args()

    routes = backend_routes()
    calls = mobile_calls()

    bad = []
    for f, verb, paths in calls:
        v = verdict_for(verb, paths, routes)
        if v:
            bad.append((f, *v))

    print(f'后端路由 {len(routes)} 条 | 移动端调用 {len(calls)} 处')
    if not bad:
        # 不用 emoji：Windows 控制台默认 GBK 编码，✅ 会直接 UnicodeEncodeError
        print('\n可疑 0 条')
        return 0

    print(f'\n可疑 {len(bad)} 条：')
    for f, verb, path, why in bad:
        print(f'  {verb:6} {path:55} {why}  | {f}')

    if args.check:
        print('\n--check：有可疑项，退出 1')
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
