#!/usr/bin/env python3
"""契约文档后补端点目录生成器（Q2，checkpoint 2026-11-16）：把 backend 中
「api-contract.md 未记载」的端点以**指针级**条目补进文档附录——

  | METHOD | 路径 | 控制器 |

不含字段级契约（零捏造：字段形状以控制器源码为准，语义叙事在各里程碑
偏差文档 docs/m*-lightup-deviations.md）。附录在生成器标记之间，重复运行
幂等刷新；手工编辑会被下次运行覆盖。

用法：
  python -I scripts/dev/gen-contract-appendix.py [--check]
    --check  附录与后端面不一致即 exit 1（CI 用：先刷新成临时内容再比对）
"""
from __future__ import annotations

import re
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
DOC = ROOT / 'docs' / 'api-contract.md'
JAVA_ROOT = ROOT / 'backend'

sys.path.insert(0, str(ROOT / 'scripts' / 'dev'))
from api_surface import _METHOD_ANN, PREFIX_RE, backend_endpoints  # noqa: E402

BEGIN = '<!-- BEGIN: generated-endpoint-appendix（scripts/dev/gen-contract-appendix.py 生成，勿手改） -->'
END = '<!-- END: generated-endpoint-appendix -->'

HEADER = f"""{BEGIN}

## 附录：端点目录（指针级，机器生成）

> 2026-11-16 契约对账（contract-doc-audit）落地：本目录是**全量**端点索引
> （方法 + 路径 + 所在控制器，含正文已展开者——本目录是唯一带控制器归属的
> 机械索引）；字段形状以控制器源码为准，语义叙事在正文与各里程碑偏差文档
> docs/m*-lightup-deviations.md。新增端点后运行
> `python -I scripts/dev/gen-contract-appendix.py` 刷新；CI 以
> `contract-doc-audit --check` 守线（后端有、正文与附录皆无 → 失败）。
"""


def endpoints_with_controller() -> dict[tuple[str, str], str]:
    """(METHOD, 归一路径) → 控制器类名。与 api_surface.backend_endpoints 同款
    正则与归一口径，仅额外记录来源文件（同名端点多控制器时列全部）。"""
    found: dict[tuple[str, str], set[str]] = defaultdict(set)
    for p in sorted(JAVA_ROOT.rglob('*.java')):
        if 'test' in p.parts or 'target' in p.parts:
            continue
        # 与 backend_endpoints 同款：读原文（strip_comments 会抹掉字符串字面量，
        # 注解里的路径随之全盲——首轮 473 条全 fallback ？ 的教训）
        text = p.read_text(encoding='utf-8', errors='ignore')
        prefixes = PREFIX_RE.findall(text) or ['']
        for pre in prefixes:
            for m in _METHOD_ANN.finditer(text):
                verb = m.group(1).upper()
                # M106：注解参数里是**带引号的字符串字面量**，必须剥引号再拼路径。
                # 不剥会让 key 变成 (verb, '"/api/x"')，与 backend_endpoints 的
                # (verb, 'api/x') 对不上 → rows 里全部 fallback 成「？」。
                # 旧版 --check 之所以报「in sync」是假绿：写出与检查走同一条错误
                # 逻辑，两边一起错；只有真去读附录内容才看得出控制器名全丢了。
                raw = (m.group(2) or '').strip()
                if raw.startswith('{') and raw.endswith('}'):
                    raw = raw[1:-1]
                candidates = ([s.strip().strip('"\'') for s in raw.split(',')
                               if not s.strip() or s.strip().startswith(('"', '{'))]
                              if raw else [''])
                candidates = [c for c in candidates if c == '' or c.startswith('/')]
                for path in candidates:
                    full = (pre.rstrip('/') + '/' + path.lstrip('/')).strip('/')
                    full = re.sub(r'\{[^}]*\}', '{}', full)
                    if full.startswith('api/'):
                        full = full[len('api/'):]
                    found[(verb, full)].add(p.stem)
    return {k: ', '.join(sorted(v)) for k, v in sorted(found.items())}


def render(rows: dict[tuple[str, str], str]) -> str:
    by_group: dict[str, list[tuple[str, str, str]]] = defaultdict(list)
    for (verb, path), ctrl in rows.items():
        display = '/health' if path == 'health' else '/api/' + path
        by_group[path.split('/', 1)[0]].append((verb, display, ctrl))
    out = [HEADER]
    for group in sorted(by_group):
        out.append(f'\n### /api/{group}（{len(by_group[group])}）\n')
        # 条目必须写成单一代码跨 `METHOD /api/path`——contract-doc-audit 的
        # 账面抽取器只认这个形态（两列表格分开写 METHOD/path 会解析不到）
        out.append('| 条目 | 控制器 |')
        out.append('|---|---|')
        for verb, display, ctrl in sorted(by_group[group], key=lambda x: (x[1], x[0])):
            out.append(f'| `{verb} {display}` | {ctrl} |')
    out.append('\n' + END)
    return '\n'.join(out)


def main() -> int:
    be = backend_endpoints(JAVA_ROOT)
    with_ctrl = endpoints_with_controller()
    # 控制器抽取与 backend_endpoints 口径差异兜底：后者缺控制器信息的条目标 ？
    rows = {k: with_ctrl.get(k, '？') for k in sorted(be)}

    text = DOC.read_text(encoding='utf-8')
    # 尾部规范统一：附录块以 END 结尾、文件以单个换行收尾——写出与 --check
    # 两条构造路径必须逐字节一致（首轮尾部多一换行致 check 恒 STALE 的教训）
    if BEGIN in text:
        pre = text.split(BEGIN, 1)[0]
        new_text = pre + render(rows) + '\n'
    else:
        new_text = text.rstrip('\n') + '\n\n---\n\n' + render(rows) + '\n'

    if '--check' in sys.argv:
        in_sync = new_text == text
        print(f'appendix {"in sync" if in_sync else "STALE"}: {len(rows)} backend endpoints')
        return 0 if in_sync else 1
    DOC.write_text(new_text, encoding='utf-8')
    print(f'appendix written: {len(rows)} backend endpoints')
    return 0


if __name__ == '__main__':
    sys.exit(main())
