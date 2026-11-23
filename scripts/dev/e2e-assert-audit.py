#!/usr/bin/env python3
"""e2e 断言防腐审计（P4，checkpoint 2026-11-12 补记·九）：静态抽取 e2e 脚本的
(端点, 方法, 期望状态码)，对三张面机械核对——

  A. 调用面  ：e2e 调的 (method, path) 后端不存在 → 契约漂移/端点改名漏网
  B. 占位断言：`=== 501` 打在已是真实路由的端点上 → 翻真后断言腐烂
  C. 公开面  ：`=== 401` 打在匿名白名单 GET 上 → 白名单扩张后断言腐烂

背景：本会话（2026-11-12 checkpoint）连抓 4 处同族腐烂——「票点亮时写死的
瞬态环境假设」（占位 501 / 认证口径 / 固定密码 / 空数据面），治理规则原是
「翻真型改动人肉 grep 全 e2e」，本脚本把它机械化。B/C 为正极性断言
（=== N）；`!== N` 属容错分支不算。数据量类断言（bars===0 之类）非静态
可判，不在本脚本范围——治理仍靠翻真时同步翻数据断言。

用法：
  python -I scripts/dev/e2e-assert-audit.py            # 报告
  python -I scripts/dev/e2e-assert-audit.py --check    # 有发现即 exit 1（CI/收尾用）
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
E2E_DIR = ROOT / 'scripts' / 'dev'
JAVA_ROOT = ROOT / 'backend'
SECURITY = JAVA_ROOT / 'stock-analysis-trading-adapter/src/main/java' \
                      / 'com/cosine/stock/adapter/web/security/WebSecurityConfig.java'

sys.path.insert(0, str(ROOT / 'scripts' / 'dev'))
from api_surface import backend_endpoints  # noqa: E402


def norm(path: str) -> str:
    """归一：去 query/前导斜杠/api 前缀；模板段 {var}/${var}/{} 与数字段、
    长 hex 段统一为 *（后端抽取器输出 'auth/me'、'alerts/{}' 形态）。"""
    p = path.split('?', 1)[0].strip('/')
    if p.startswith('api/'):
        p = p[4:]
    p = p.rstrip('/')
    p = re.sub(r'\$\{[^}]+\}', '*', p)      # ${var} 先于 {var}（否则 $ 残留）
    p = re.sub(r'\{[^}]*\}', '*', p)
    p = re.sub(r'/\d+(?=/|$)', '/*', p)
    p = re.sub(r'/[0-9a-fA-F-]{8,}(?=/|$)', '/*', p)
    return p


def anon_whitelist() -> tuple[set[str], set[str]]:
    """从 WebSecurityConfig 抽匿名面：返回（全方法 matcher 集，GET-only 集）。"""
    src = SECURITY.read_text(encoding='utf-8')
    all_method: set[str] = set()
    get_only: set[str] = set()
    # 全方法 permitAll：requestMatchers("a","b",...).permitAll()（无 HttpMethod 前缀）
    for block in re.findall(r'requestMatchers\(([^)]*)\)\.permitAll\(\)', src):
        if block.strip().startswith('HttpMethod.GET'):
            for m in re.findall(r'"([^"]+)"', block):
                get_only.add(norm(m))
            continue
        for m in re.findall(r'"([^"]+)"', block):
            all_method.add(norm(m))
    return all_method, get_only


def wildmatch(template: str, concrete: str) -> bool:
    """归一后 * 通配匹配（template 侧 * 可跨一段或精确）。"""
    if template == concrete:
        return True
    pat = '^' + re.escape(template).replace(r'\*', '[^/]+/?') + '/?$'
    return re.match(pat, concrete + '/') is not None or re.match(pat, concrete) is not None


def extract_calls(src: str) -> tuple[set[tuple[str, str]], set[str]]:
    """抽取单个 e2e 脚本的调用面：返回（显式 (method, 归一 path) 集，裸 path 集）。

    供本脚本 main 与 acceptance-coverage.py（Q3 验收覆盖对账）共用——单一真源。
    """
    lines = src.splitlines()
    # 剥注释（保留换行 → 行号稳定）：块注释 //... 行注释；URL 的 // 不剥
    # （前面不能是 : 字母数字）。注释里的端点文档（"POST /api/x" 形态）是
    # 上轮腐烂的噪音源，必须先剥再抽。
    clean = re.sub(r'/\*.*?\*/',
                   lambda m: re.sub(r'[^\n]', ' ', m.group(0)), src, flags=re.S)
    clean = re.sub(r'(?<![:"\w])//.*',
                   lambda m: re.sub(r'[^\n]', ' ', m.group(0)), clean)
    explicit: set[tuple[str, str]] = set()
    all_paths: set[str] = set()
    # 方法↔路径紧邻配对：同行 / 跨行先后 / 路径在前 method 在 options（可跨行）
    # 前缀字符含 `}`（M90）：模板串形态 `fetch(`${BACKEND}/api/x`, {...})` 里
    # `/api/` 前面是插值闭合花括号而非引号——此前整类调用面抽不到，三条复盘
    # 流（analyze/premarket/midday）在覆盖表里长期挂零就是此因。
    adj = re.compile(
        r"['\"](GET|POST|PUT|DELETE|PATCH)['\"],\s*['\"`}]((?:/api/)[A-Za-z0-9_/${}().*?=&-]+)|"
        r"['\"](GET|POST|PUT|DELETE|PATCH)['\"],?\s*\n\s*['\"`}]((?:/api/)[A-Za-z0-9_/${}().*?=&-]+)|"
        r"['\"`}]((?:/api/)[A-Za-z0-9_/${}().*?=&-]+)['\"`],?\s*\n?\s*\{[^}]{0,80}?method:\s*['\"](GET|POST|PUT|DELETE|PATCH)['\"]")
    for m in adj.finditer(clean):
        path = m.group(2) or m.group(4) or m.group(5)
        method = m.group(1) or m.group(3) or m.group(6)
        explicit.add((method, path))
        all_paths.add(path)
    for p in re.findall(r"['\"`}]((?:/api/)[A-Za-z0-9_/${}().*?=&-]+)", clean):
        all_paths.add(p)
    return explicit, all_paths


def main() -> int:
    be = {tuple(x) for x in backend_endpoints(JAVA_ROOT)}
    be_norm: set[tuple[str, str]] = {(m.upper(), norm(p)) for m, p in be}
    all_method, get_only = anon_whitelist()
    all_method = {norm(x) for x in all_method}
    get_only = {norm(x) for x in get_only}

    findings: list[str] = []
    e2e_files = sorted(E2E_DIR.glob('e2e-*.mjs'))
    for f in e2e_files:
        src = f.read_text(encoding='utf-8', errors='replace')
        explicit, all_paths = extract_calls(src)
        lines = src.splitlines()
        # 状态断言：路径出现行的 ±2 行内的正极性 `=== NNN`
        statuses_by_path: dict[str, set[str]] = {}
        for i, ln in enumerate(lines):
            for p in re.findall(r"['\"`]((?:/api/)[A-Za-z0-9_/${}.*?=&-]+)", ln):
                window = '\n'.join(lines[max(0, i - 2):i + 3])
                statuses_by_path.setdefault(p, set()).update(
                    re.findall(r"===\s*(\d{3})", window))
        seen: dict[tuple[str, str], set[str]] = {}
        for m, p in explicit:
            seen.setdefault((m, norm(p)), set()).update(statuses_by_path.get(p, set()))
        for p in all_paths:
            if not any(pp == p for _, pp in explicit):
                seen.setdefault(('GET', norm(p)), set()).update(
                    statuses_by_path.get(p, set()))
        for (method, path), statuses in sorted(seen.items()):
            hits = [bp for bm, bp in be_norm
                    if bm == method and wildmatch(bp, path)]
            if not hits:
                findings.append(
                    f"A {f.name}: {method} {path} — 后端无此路由（改名/漂移?）")
                continue
            real = bool(hits)
            if '501' in statuses and real:
                findings.append(
                    f"B {f.name}: {method} {path} 期望 501 — 端点已真实（占位断言腐烂）")
            if '401' in statuses and method == 'GET' and any(
                    wildmatch(w, path) for w in get_only | all_method):
                findings.append(
                    f"C {f.name}: GET {path} 期望 401 — 在匿名白名单上（公开面断言腐烂）")

    print(f'e2e files: {len(e2e_files)}  backend endpoints: {len(be)}')
    if findings:
        print(f'\n== 发现 {len(findings)} 条 ==')
        for x in findings:
            print(x)
    else:
        print('== 0 发现：e2e 调用面/占位断言/公开面断言 全对齐 ==')
    if '--check' in sys.argv:
        return 1 if findings else 0
    return 0


if __name__ == '__main__':
    sys.exit(main())
