#!/usr/bin/env python3
"""验收覆盖对账（Q3，checkpoint 2026-11-16 补记·二十二）：后端路由面 × 两条
验收面（e2e-*.mjs / FlowTest）交叉，产出「零验收覆盖端点」清单。

纯**信息报告**，不是门禁：473 端点大量属于 UI 消费面（vendor 前端真调用、
由 LIVE 守线与 tsc 探测兜着），零 e2e/FlowTest 覆盖 ≠ 缺陷——清单的用途是
为「下次翻真/补验收」提供靶子与优先级参考。

抽取口径：
  e2e  ：e2e-assert-audit.extract_calls（重构为公共函数，单一真源）
  Flow ：backend/start/src/test 的 *FlowTest.java + testsupport/Api.java，
         形态 `call(..., "METHOD", "/api/path", ...)`——方法字面量紧邻路径字面量
  归一 ：contract-doc-audit.norm（同款口径）；覆盖判定用双向 wildmatch
         （测试侧具体 id 段归一成 * 后与后端 {} 段互配）

用法：
  python -I scripts/dev/acceptance-coverage.py                 # 摘要到 stdout
  python -I scripts/dev/acceptance-coverage.py --emit          # 报告落 docs/upstream/
"""
from __future__ import annotations

import re
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
REPORT = ROOT / 'docs' / 'upstream' / 'acceptance-coverage.md'
START_TEST = ROOT / 'backend' / 'start' / 'src' / 'test'

sys.path.insert(0, str(ROOT / 'scripts' / 'dev'))
import importlib.util  # noqa: E402

from api_surface import backend_endpoints  # noqa: E402


def _load(name: str, file: str):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'scripts' / 'dev' / file)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


_cda = _load('contract_doc_audit', 'contract-doc-audit.py')
_eaa = _load('e2e_assert_audit', 'e2e-assert-audit.py')
norm = _cda.norm
extract_calls = _eaa.extract_calls
wildmatch = _eaa.wildmatch


def _concat_tail(src: str, pos: int, base: str) -> str:
    """从 `pos`（首段字面量闭合引号之后）沿 Java 字符串拼接链续拼路径。

    返回**拼好的完整路径**（无拼接时原样返回 `base`）。只认两种续接：
    `+ "字面量"` 原样拼；`+ 表达式` 归一为一段 `*`。遇到 `+` 之外的字符
    （逗号/括号/换行后的语句）即停。上限 6 段——防病态输入跑飞；正常端点
    最多三四段。斜杠去重：base 已以 `/` 结尾时表达式段只补 `*`（否则会出现
    `groups//*/clear` 这种双斜杠，`norm` 后与后端模板匹配不上）。
    """
    acc = base
    cursor = pos
    for _ in range(6):
        m = re.match(r'\s*\+\s*', src[cursor:])
        if not m:
            break
        cursor += m.end()
        lit = re.match(r'"([^"\\]*)"', src[cursor:])
        if lit:
            acc += lit.group(1)
            cursor += lit.end()
            continue
        # 表达式段（变量/方法调用/字符串方法链）→ 一段通配
        expr = re.match(r'[^+;,)\n]{1,80}', src[cursor:])
        if not expr:
            break
        acc += '*' if acc.endswith('/') else '/*'
        cursor += expr.end()
    return acc


def flowtest_pairs() -> set[tuple[str, str]]:
    """FlowTest 面：(method, 归一 path)。剥注释后抽 METHOD 相邻 path 对。

    第三形态（2026-11-16 自检补）：流式 helper 调用（readNdjsonUntil=POST /
    readSseUntilTerminal=GET）的 URL 是拼接形态（`"http://..." + port +
    "/api/x"`，甚至跨行分段）——方法字面量不相邻，按 helper 名定方法、取调用
    语句窗口内的 /api/ 片段。多段拼接（runs/{id}/events）只记片段，孤儿键
    不匹配后端即无害（覆盖判定以后端键为锚）。
    """
    out: set[tuple[str, str]] = set()
    files = sorted(START_TEST.rglob('*.java'))
    for f in files:
        src = f.read_text(encoding='utf-8', errors='ignore')
        clean = re.sub(r'/\*.*?\*/',
                       lambda m: re.sub(r'[^\n]', ' ', m.group(0)), src, flags=re.S)
        clean = re.sub(r'(?<![:("\w])//.*',
                       lambda m: re.sub(r'[^\n]', ' ', m.group(0)), clean)
        # 第一形态路径放宽（M33）：/health 等 FastAPI 形状探针不带 /api 前缀
        # （vendor api.ts 与 WebSecurityConfig 白名单同按 /health）——前缀可选；
        # 仍须紧跟方法字面量，且覆盖判定以后端端点集为锚，多收无害。
        for m in re.finditer(
                r'"(GET|POST|PUT|DELETE|PATCH)"\s*,\s*\n?\s*"(/(?:api/)?[A-Za-z0-9_/{}.$*?=&-]+)"',
                clean):
            out.add((m.group(1), norm(m.group(2))))
            # 第五形态（M90）：字符串拼接路径——`"POST", "/api/watchlist/groups/"
            # + gid + "/members/" + sym`。首段字面量被上一行收成半截模板（
            # `watchlist/groups`），与后端 `watchlist/groups/*/members/*` 匹配
            # 不上 → 已测端点被误报成零覆盖（M89 实测：自选分组 members/clear
            # 三端点其实 WatchlistApiFlowTest 全测过）。沿 `+` 链续拼：字面量段
            # 原样、表达式段归一为 *，再整体归一。
            assembled = _concat_tail(clean, m.end(), m.group(2))
            if assembled != m.group(2):
                out.add((m.group(1), norm(assembled)))
        # 第六形态（M92）：表驱动 `"METHOD:/api/path"` 单字符串——
        # SettingsTabsParityFlowTest 把二十多个面板端点写成
        # `List.of("POST:/api/definitions/smoke", ...)` 后循环 call，
        # 方法/路径不是两个相邻字面量而是冒号分隔的一个串。此前整批（settings /
        # definitions / ext-pages / extension-packages / import-center /
        # pages-admin / custom source-packages / config-backup 共 25+ 端点）
        # 全被误报零覆盖。
        for m in re.finditer(
                r'"(GET|POST|PUT|DELETE|PATCH):(/(?:api/)?[A-Za-z0-9_/{}_.$*-]+)"', clean):
            out.add((m.group(1), norm(m.group(2))))
        # 第七形态（M92）：本地方法名 helper——`callPost(client, "/api/x", body)`。
        # 方法字面量在 helper 定义里（`Api.call(port, client, "POST", path, ...)`），
        # 调用点是变量名。StrategyCatalogApiFlowTest 的 callGet/callPost/callPatch/
        # callDelete 四件套即此形态，导致 strategies 族九端点全被误报零覆盖。
        # 认法：先抽本文件内的 `Name(...) { ... Api.call(..., "METHOD", ...) }` 定义
        # 建表，再用表把 `Name(..., "/api/x"` 调用点还原成 (METHOD, path)。
        helpers: dict[str, str] = {}
        for hm in re.finditer(
                r'\b(\w+)\s*\([^)]*\)\s*(?:throws[^{]*)?\{([^{}]{0,400})\}', clean):
            inner = hm.group(2)
            mm = re.search(r'"(GET|POST|PUT|DELETE|PATCH)"\s*,', inner)
            if mm:
                helpers[hm.group(1)] = mm.group(1)
        for name, method in helpers.items():
            for cm in re.finditer(
                    re.escape(name) + r'\s*\([^;]{0,200}?"(/(?:api/)?[A-Za-z0-9_/{}_.$*-]+)"', clean):
                assembled = _concat_tail(clean, cm.end() - 1, cm.group(1))
                out.add((method, norm(assembled)))
        for helper, method in (('readNdjsonUntil', 'POST'),
                               ('readSseUntilTerminal', 'GET')):
            for hm in re.finditer(re.escape(helper) + r'\(', clean):
                tail = clean[hm.end():]
                semi = tail.find(';')
                window = tail[:semi] if 0 <= semi <= 600 else tail[:600]
                for pm in re.finditer(r'"(/api/[A-Za-z0-9/{}_.-]+)"', window):
                    out.add((method, norm(pm.group(1))))
        # 第四形态：裸 HttpRequest.newBuilder().uri(URI.create(... + "/api/x"))
        # 链式 builder（AiAnalyzeFlowTest/RpsRotationApiFlowTest 等）——方法
        # 字面量是 .POST(...) 形态，取 uri 行±3 行窗内的 .METHOD(；找不到不猜。
        # M90 续拼：`"http://127.0.0.1:" + port + "/api/x/{id}/export"` 里首段
        # 字面量不是路径（是 host），路径在第二段——逐字面量试拼，任一段归一后
        # 以已知后端族开头即收（ResearchArtifactApiFlowTest export 长期挂零即此因）。
        # 跨行续拼：URI.create(...) 常把 `+ "/api/..."` 折到下一行
        # （ResearchArtifactApiFlowTest 形态），故对 i..i+3 拼成一段再找路径。
        lines = clean.splitlines()
        for i, ln in enumerate(lines):
            if 'URI.create' not in ln:
                continue
            window = '\n'.join(lines[i:i + 4])
            mm = re.search(r'\.(POST|GET|PUT|DELETE|PATCH)\(', window)
            if not mm:
                continue
            joined = ' '.join(lines[i:i + 4])
            for pm in re.finditer(r'"(/(?:api/)?[A-Za-z0-9_/{}_.$*-]+)"', joined):
                assembled = _concat_tail(joined, pm.end(), pm.group(1))
                out.add((mm.group(1), norm(assembled)))
    return out


def e2e_pairs() -> set[tuple[str, str]]:
    """e2e 面：显式 (method, path) + 裸 path 推断 GET（与防腐审计同口径）。"""
    out: set[tuple[str, str]] = set()
    for f in sorted(ROOT.joinpath('scripts', 'dev').glob('e2e-*.mjs')):
        explicit, all_paths = extract_calls(
            f.read_text(encoding='utf-8', errors='replace'))
        for m, p in explicit:
            out.add((m.upper(), norm(p)))
        for p in all_paths:
            if not any(pp == p for _, pp in explicit):
                out.add(('GET', norm(p)))
    return out


def family_label(group: str) -> str:
    """组标题如实：托管路由族（真 URL 无 /api 前缀）→ /{g}；其余 → /api/{g}。

    提取器统一剥掉 api/ 前缀（api_surface 输出约定），无法从输出自辨；
    托管路由目前仅 /m（移动壳）与 /health（存活探针）两族，新增时在此登记。"""
    return f'/{group}' if group in HOSTING_FAMILIES else f'/api/{group}'


# 托管路由族（见 family_label）
HOSTING_FAMILIES = {'m', 'health'}


def item_path(group: str, p: str) -> str:
    """条目 URL 如实（同 family_label 口径）。"""
    return f'/{p}' if group in HOSTING_FAMILIES else f'/api/{p}'


def main() -> int:
    be = {(m.upper(), norm(p)) for m, p in backend_endpoints(ROOT / 'backend')}
    e2e = e2e_pairs()
    flow = flowtest_pairs()

    covered: dict[tuple[str, str], list[str]] = defaultdict(list)
    for m, p in sorted(be):
        if any(em == m and (wildmatch(ep, p) or wildmatch(p, ep)) for em, ep in e2e):
            covered[(m, p)].append('e2e')
        if any(fm == m and (wildmatch(fp, p) or wildmatch(p, fp)) for fm, fp in flow):
            covered[(m, p)].append('flow')

    zero = sorted(k for k in be if k not in covered)
    by_group: dict[str, list[tuple[str, str]]] = defaultdict(list)
    for m, p in zero:
        by_group[p.split('/', 1)[0]].append((m, p))

    print(f'backend: {len(be)}  e2e-covered: {len([k for k, v in covered.items() if "e2e" in v])}'
          f'  flow-covered: {len([k for k, v in covered.items() if "flow" in v])}'
          f'  zero-coverage: {len(zero)}')

    if '--emit' not in sys.argv:
        for g in sorted(by_group):
            print(f'\n### {family_label(g)}（{len(by_group[g])}）')
            for m, p in by_group[g]:
                print(f'   {m} {item_path(g, p)}')
        return 0

    lines = [
        '# 验收覆盖对账（机器生成，勿手改）',
        '',
        '> `scripts/dev/acceptance-coverage.py --emit` 产出（checkpoint 补记·二十二）。',
        '> 零覆盖 ≠ 缺陷：UI 消费面由 vendor LIVE 守线与 tsc 探测兜着；本清单是',
        '> 「下次翻真 / 补验收」的靶子清单。刷新：`python -I scripts/dev/acceptance-coverage.py --emit`',
        '',
        f'- 后端端点：**{len(be)}**',
        f'- e2e 覆盖：{len([k for k, v in covered.items() if "e2e" in v])}',
        f'- FlowTest 覆盖：{len([k for k, v in covered.items() if "flow" in v])}',
        f'- 双面覆盖：{len([v for v in covered.values() if len(v) == 2])}',
        f'- **零验收覆盖：{len(zero)}**（下列）',
        '',
    ]
    for g in sorted(by_group):
        lines.append(f'## {family_label(g)}（{len(by_group[g])}）')
        lines.append('')
        for m, p in by_group[g]:
            lines.append(f'- `{m} {item_path(g, p)}`')
        lines.append('')
    REPORT.write_text('\n'.join(lines), encoding='utf-8')
    print(f'report written: {REPORT}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
