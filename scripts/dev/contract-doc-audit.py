#!/usr/bin/env python3
"""契约文档覆盖审计（Q2，checkpoint 2026-11-16）：api-contract.md 是对外契约的
唯一总账（ADR-0006 双前端双契约的桌面面 + 后续里程碑陆续补记）。本脚本对账
文档面 vs 后端真实路由面（api_surface 可信抽取器），双向找腐烂：

  A. doc-rot     ：文档记载的 (METHOD, path) 后端已不存在 → 端点改名/删除后
                   文档没跟上（同族于 e2e-assert-audit 的 B/C 类）
  B. doc-gap     ：后端真实路由文档全无记载 → 新端点漏账

文档形态（2026-11-16 实测）：端点一律以 `` `METHOD /api/path` `` 代码跨出现
（H4 条目标题、正文 bullet、§1.4 流式清单），无表格行形态。代码围栏内的
出现是示例/载荷，不算账面（先剥围栏再抽）。

基线：docs/upstream/contract-doc-baseline.json 收录「已裁定接受」的发现
（doc-gap 暂缓补账 / doc-rot 有意保留历史记载），--check 时扣除。

用法：
  python -I scripts/dev/contract-doc-audit.py            # 报告
  python -I scripts/dev/contract-doc-audit.py --check    # 基线外有发现即 exit 1
  python -I scripts/dev/contract-doc-audit.py --emit-baseline  # 当前发现写基线
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
DOC = ROOT / 'docs' / 'api-contract.md'
BASELINE = ROOT / 'docs' / 'upstream' / 'contract-doc-baseline.json'

sys.path.insert(0, str(ROOT / 'scripts' / 'dev'))
from api_surface import backend_endpoints  # noqa: E402


def norm(path: str) -> str:
    """归一：去 query/前导斜杠/api 前缀；模板段 {var}/${var}/{} 与数字段统一
    为 *（与 e2e-assert-audit 同款口径，后端抽取器输出 'alerts/{}' 形态）。"""
    p = path.split('?', 1)[0].strip('/')
    if p.startswith('api/'):
        p = p[4:]
    p = p.rstrip('/')
    p = re.sub(r'\$\{[^}]+\}', '*', p)      # ${var} 先于 {var}（否则 $ 残留）
    p = re.sub(r'\{[^}]*\}', '*', p)
    p = re.sub(r'/\d+(?=/|$)', '/*', p)
    return p


def wildmatch(template: str, concrete: str) -> bool:
    """归一后 * 通配匹配（template 侧 * 可跨一段或精确）。"""
    if template == concrete:
        return True
    pat = '^' + re.escape(template).replace(r'\*', '[^/]+/?') + '/?$'
    return re.match(pat, concrete + '/') is not None or re.match(pat, concrete) is not None


def doc_pairs() -> set[tuple[str, str]]:
    """从文档抽 (METHOD, 归一 path) 账面：剥代码围栏后取 METHOD+path 代码跨。

    两条形态规则（2026-11-16 首轮 30 条假阳性教训）：
    1. 只收**全限定** `/api/...`（及根面白名单 /health）——散文简写（`GET /{id}/rows`
       这类基座省略形态，§ext-data/paper-trade 小节大量存在）不是账面，全限定
       条目同一端点必有一份。
    2. 同行含「未移植」标记的跳过——TSP 上游契约有意不移植的条目（如
       backtest/optimize/stream SSE）在文档里如实保留但不算腐烂。
    """
    src = DOC.read_text(encoding='utf-8')
    # 剥围栏（保留换行）：围栏内是请求/载荷示例，非账面条目
    clean = re.sub(r'```.*?```', lambda m: re.sub(r'[^\n]', ' ', m.group(0)), src, flags=re.S)
    lines = clean.splitlines()
    pairs: set[tuple[str, str]] = set()
    for i, ln in enumerate(lines):
        if '未移植' in ln:
            continue
        for m in re.finditer(r'`(GET|POST|PUT|DELETE|PATCH)\s+(/[A-Za-z0-9_/${}.*?=&-]+)`', ln):
            path = m.group(2)
            if not (path.startswith('/api/') or path in ('/health', '/m', '/m/')):
                continue
            pairs.add((m.group(1).upper(), norm(path)))
    return pairs


def main() -> int:
    be = set(backend_endpoints(ROOT / 'backend'))
    be_norm = {(m.upper(), norm(p)) for m, p in be}
    doc = doc_pairs()

    doc_rot = sorted(
        (m, p) for m, p in doc
        if not any(bm == m and wildmatch(bp, p) for bm, bp in be_norm))
    doc_gap = sorted(
        (m, p) for m, p in be_norm
        if not any(dm == m and wildmatch(dp, p) for dm, dp in doc))

    print(f'backend endpoints: {len(be_norm)}  doc pairs: {len(doc)}')
    for label, items in (('A doc-rot（文档记载、后端已无）', doc_rot),
                         ('B doc-gap（后端真实、文档未载）', doc_gap)):
        print(f'\n== {label}: {len(items)} ==')
        for m, p in items:
            print(f'   {m} {p}')

    baseline: dict = {'doc_rot': [], 'doc_gap': []}
    if BASELINE.exists():
        baseline = json.loads(BASELINE.read_text(encoding='utf-8'))
    base_rot = {(x[0], x[1]) for x in baseline.get('doc_rot', [])}
    base_gap = {(x[0], x[1]) for x in baseline.get('doc_gap', [])}
    fresh_rot = [x for x in doc_rot if (x[0], x[1]) not in base_rot]
    fresh_gap = [x for x in doc_gap if (x[0], x[1]) not in base_gap]

    if '--emit-baseline' in sys.argv:
        BASELINE.write_text(
            json.dumps({'doc_rot': [list(x) for x in doc_rot],
                        'doc_gap': [list(x) for x in doc_gap]},
                       ensure_ascii=False, indent=2) + '\n',
            encoding='utf-8')
        print(f'\nbaseline emitted: {BASELINE} '
              f'(rot {len(doc_rot)} / gap {len(doc_gap)})')
        return 0

    fresh = fresh_rot + fresh_gap
    if fresh:
        print(f'\n== 基线外发现 {len(fresh)} 条 ==')
        for x in fresh:
            print(f'   {x[0]} {x[1]}')
    else:
        print('\n== 0 基线外发现：契约文档与后端面对账齐平 ==')
    if '--check' in sys.argv:
        return 1 if fresh else 0
    return 0


if __name__ == '__main__':
    sys.exit(main())
