#!/usr/bin/env python3
"""守护（Guardian）写面归属闸门守卫（M107）：`GuardianTspController` 上
每一个「写」映射（POST/PATCH/PUT/DELETE）的方法体里都必须调用
`adminGate.requireAdmin()`，除非它显式列在下面的白名单里并写明理由。

## 为什么需要

守护档案池是**全局单份**（键=策略 id，策略目录全局共享），所以写面必须
收敛 ADMIN，否则任一普通用户 `drop` 就能删掉别人的守护档案。这类「新增一条
写端点忘了加门」的回归**在编译/tsc/功能测试里全是绿的**——功能测试通常用
ADMIN 会话跑，403 分支根本不会被触到（只有 FlowTest 里那条逐条点名的用例
会红，而它要求新端点一出现就同步更新枚举）。

本脚本把「新增写端点」与「加门」绑在一起：端点一出现、正文里没有门 → CI 红。

## 判据

1. 从 `GuardianTspController.java` 抽出所有类级之外的方法级映射注解；
2. 只取写动词（POST/PATCH/PUT/DELETE）；
3. 方法体（按大括号配平截取）内不得缺少 `adminGate.requireAdmin()`；
4. 白名单（`ALLOW`，键 = "VERB path"）内的条目跳过，理由必须写在值里——
   白名单是**有意的缺口清单**，不是静默豁免。

## 已知抽取口径

- 注解写法是 `@PostMapping("/guardian/run")` 或带只读/消费属性；
  路径取第一个字符串字面量。
- `@RequestMapping` 类级基路径拼在前面（Spring 语义，方法级路径永远追加）。
- 方法体从签名后的第一个 `{` 起按花括号配平——注释里的花括号已剔除。

用法：
  python -I scripts/dev/check-guardian-admin-gate.py           # 报告
  python -I scripts/dev/check-guardian-admin-gate.py --check   # 有缺口即 exit 1
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
CONTROLLER = (ROOT / 'backend/stock-analysis-trading-adapter/src/main/java'
              / 'com/cosine/stock/adapter/web/tsp/GuardianTspController.java')

GATE = 'adminGate.requireAdmin()'

WRITE_ANN = re.compile(r'@(Post|Put|Patch|Delete)Mapping\s*\(([^)]*)\)')
CLASS_ANN = re.compile(r'@RequestMapping\s*\(\s*"([^"]*)"\s*\)')

# 有意的缺口清单：键 "VERB /api/path"。值 = 理由（必须非空，白名单即文档）。
ALLOW: dict[str, str] = {}


def strip_comments(text: str) -> str:
    """剔除 // 与 /* */ 注释（保留字符串字面量与换行，便于后续按行定位）。"""
    out: list[str] = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        two = text[i:i + 2]
        if two == '//':
            while i < n and text[i] != '\n':
                i += 1
        elif two == '/*':
            i += 2
            while i < n and text[i:i + 2] != '*/':
                out.append('\n' if text[i] == '\n' else ' ')
                i += 1
            i += 2
        elif c == '"':
            out.append(c)
            i += 1
            while i < n:
                if text[i] == '\\':
                    out.append(text[i:i + 2])
                    i += 2
                    continue
                out.append(text[i])
                if text[i] == '"':
                    i += 1
                    break
                i += 1
        else:
            out.append(c)
            i += 1
    return ''.join(out)


def body_of(text: str, start: int) -> str:
    """从 start（某方法的签名起点）向后找第一个 `{`，按花括号配平返回方法体。"""
    open_at = text.find('{', start)
    if open_at < 0:
        return ''
    depth = 0
    for i in range(open_at, len(text)):
        if text[i] == '{':
            depth += 1
        elif text[i] == '}':
            depth -= 1
            if depth == 0:
                return text[open_at:i + 1]
    return text[open_at:]


def mappings(text: str) -> list[tuple[str, str, str]]:
    """返回 [(VERB, 完整路径, 方法体)]，路径已拼上类级基路径。"""
    base_match = CLASS_ANN.search(text)
    base = base_match.group(1) if base_match else ''
    out: list[tuple[str, str, str]] = []
    for m in WRITE_ANN.finditer(text):
        args = m.group(2)
        literal = re.search(r'"([^"]*)"', args)
        path = literal.group(1) if literal else ''
        # Spring：方法级路径恒追加在类级基路径之后（不以 / 开头也不是绝对覆盖）
        full = '/' + '/'.join(p.strip('/') for p in (base, path) if p.strip('/'))
        out.append((m.group(1).upper(), full, body_of(text, m.end())))
    return out


def scan(text: str) -> tuple[list[str], list[str], list[str], list[str]]:
    """纯函数（供 test_guardian_admin_gate.py 直接驱动，不必改真实文件）：

    返回 (全部写端点, 已加门, 白名单命中, 缺门)。判据与上方 docstring 一致。
    """
    rows = mappings(strip_comments(text))
    every: list[str] = []
    gated: list[str] = []
    allowed: list[str] = []
    missing: list[str] = []
    for verb, path, body in rows:
        key = f'{verb} {path}'
        every.append(key)
        if GATE in body:
            gated.append(key)
        elif key in ALLOW and ALLOW[key].strip():
            allowed.append(key)
        else:
            missing.append(key)
    return every, gated, allowed, missing


def main() -> int:
    text = CONTROLLER.read_text(encoding='utf-8', errors='ignore')
    every, gated, allowed, missing = scan(text)

    print(f'守护写端点 {len(every)} 条 | 已加门 {len(gated)} | 白名单 {len(allowed)} '
          f'| 缺门 {len(missing)}')
    for key in gated:
        print(f'  [GATE] {key}')
    for key in allowed:
        print(f'  [ALLOW] {key} —— {ALLOW[key]}')
    for key in missing:
        print(f'  [MISSING] {key}：方法体内没有 {GATE}')

    if missing:
        print('\n每个写映射都必须在正文首部调用 adminGate.requireAdmin()（M107）；'
              '确认为有意缺口时加进 ALLOW 并写明理由。')
        return 1 if '--check' in sys.argv else 0
    if not every:
        print('抽取到 0 条写端点——抽取器本身失效（控制器改了注解形态？）')
        return 1 if '--check' in sys.argv else 0
    print('OK: 守护写面归属闸门全覆盖')
    return 0


if __name__ == '__main__':
    sys.exit(main())